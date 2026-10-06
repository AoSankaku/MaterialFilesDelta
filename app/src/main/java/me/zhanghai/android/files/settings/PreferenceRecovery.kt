/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.settings

import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import java.io.DataOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import me.zhanghai.android.files.app.RecoveryStore
import me.zhanghai.android.files.compat.withInitial

/** Keeps a private copy of a bad preference before removing only that preference. */
object PreferenceRecovery {
    private const val BACKUP_DIRECTORY_NAME = "preference-recovery"
    private const val BACKUP_MAGIC = 0x4D465052 // MFPR
    private const val BACKUP_VERSION = 1

    private val repairLock = Any()
    private val repairsInProgress = ThreadLocal::class.withInitial { mutableSetOf<RepairKey>() }

    /** Returns true only when the value was backed up and its key was removed successfully. */
    fun repair(
        context: Context,
        preferences: SharedPreferences,
        preferencesName: String,
        key: String,
        exception: RuntimeException
    ): Boolean = synchronized(repairLock) {
        if (!preferences.contains(key)) {
            return@synchronized true
        }
        RecoveryStore(context.applicationContext ?: context)
            .recordRepair("settings", exception)

        val backupWritten = try {
            writeBackup(context, preferences, preferencesName, key)
        } catch (_: Exception) {
            false
        }
        if (!backupWritten) {
            return@synchronized false
        }

        val repairKey = RepairKey(preferences, key)
        repairsInProgress.get().add(repairKey)
        try {
            preferences.edit().remove(key).commit()
        } finally {
            repairsInProgress.get().remove(repairKey)
        }
    }

    internal fun isRepairing(preferences: SharedPreferences, key: String?): Boolean =
        key != null && RepairKey(preferences, key) in repairsInProgress.get()

    private fun writeBackup(
        context: Context,
        preferences: SharedPreferences,
        preferencesName: String,
        key: String
    ): Boolean {
        val value = try {
            snapshotValue(preferences.all[key])
        } catch (_: RuntimeException) {
            return false
        } ?: return false

        val directory = File(context.noBackupFilesDir, BACKUP_DIRECTORY_NAME)
        if (!directory.exists() && !directory.mkdirs()) {
            return false
        }
        val fileName = sha256("$preferencesName\u0000$key") + "-" + UUID.randomUUID() + ".bin"
        val atomicFile = AtomicFile(File(directory, fileName))
        val output = try {
            atomicFile.startWrite()
        } catch (_: Exception) {
            return false
        }
        try {
            DataOutputStream(output).apply {
                writeInt(BACKUP_MAGIC)
                writeInt(BACKUP_VERSION)
                writeString(preferencesName)
                writeString(key)
                writeValue(value)
                flush()
            }
            atomicFile.finishWrite(output)
        } catch (_: Exception) {
            try {
                atomicFile.failWrite(output)
            } catch (_: Exception) {
                // Keep the original preference when the backup could not be completed.
            }
            return false
        }
        return true
    }

    private fun snapshotValue(value: Any?): StoredValue? = when (value) {
        is String -> StoredValue.StringValue(value)
        is Set<*> -> {
            val strings = value.map { it as? String ?: return null }
            StoredValue.StringSetValue(strings)
        }
        is Int -> StoredValue.IntValue(value)
        is Long -> StoredValue.LongValue(value)
        is Float -> StoredValue.FloatValue(value)
        is Boolean -> StoredValue.BooleanValue(value)
        else -> null
    }

    private fun DataOutputStream.writeValue(value: StoredValue) {
        when (value) {
            is StoredValue.StringValue -> {
                writeByte(1)
                writeString(value.value)
            }
            is StoredValue.StringSetValue -> {
                writeByte(2)
                writeInt(value.values.size)
                value.values.forEach { writeString(it) }
            }
            is StoredValue.IntValue -> {
                writeByte(3)
                writeInt(value.value)
            }
            is StoredValue.LongValue -> {
                writeByte(4)
                writeLong(value.value)
            }
            is StoredValue.FloatValue -> {
                writeByte(5)
                writeFloat(value.value)
            }
            is StoredValue.BooleanValue -> {
                writeByte(6)
                writeBoolean(value.value)
            }
        }
    }

    private fun DataOutputStream.writeString(value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        writeInt(bytes.size)
        write(bytes)
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private data class RepairKey(val preferences: SharedPreferences, val key: String)

    private sealed interface StoredValue {
        data class StringValue(val value: String) : StoredValue
        data class StringSetValue(val values: List<String>) : StoredValue
        data class IntValue(val value: Int) : StoredValue
        data class LongValue(val value: Long) : StoredValue
        data class FloatValue(val value: Float) : StoredValue
        data class BooleanValue(val value: Boolean) : StoredValue
    }
}
