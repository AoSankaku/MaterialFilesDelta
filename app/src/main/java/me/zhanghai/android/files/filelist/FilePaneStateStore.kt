/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.content.Context
import android.content.Intent
import android.os.Parcel
import android.os.Parcelable
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.UUID
import java8.nio.file.Paths
import me.zhanghai.android.files.app.RecoveryStore
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.zhanghai.android.files.app.appClassLoader
import me.zhanghai.android.files.util.ParcelableListParceler
import me.zhanghai.android.files.util.ParcelableState
import me.zhanghai.android.files.util.use
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.cryptomator.VaultPaneResume
import me.zhanghai.android.files.cryptomator.physicalVaultLocation
import me.zhanghai.android.files.cryptomator.vaultResumeDirectory

/** A compact activity reference points to the pane descriptors kept in the cache. */
@Parcelize
internal class FilePaneSession(
    val panes: @WriteWith<ParcelableListParceler> List<FilePaneDescriptor>,
    val selectedId: Long,
    val nextId: Long,
    val version: Int = VERSION
) : ParcelableState {
    fun isValid(): Boolean =
        version == VERSION && panes.isNotEmpty() && panes.all { it.id >= 0 } &&
            panes.map { it.id }.distinct().size == panes.size &&
            panes.any { it.id == selectedId } && nextId > (panes.maxOfOrNull { it.id } ?: Long.MAX_VALUE)

    companion object {
        const val VERSION = 1
    }
}

@Parcelize
internal class FilePaneDescriptor(
    val id: Long,
    val intent: Intent,
    var title: String = "",
    var path: String = "",
    var state: androidx.fragment.app.Fragment.SavedState? = null
) : Parcelable

/** Stores multi-pane state outside Android's activity-state Bundle. */
internal class FilePaneStateStore internal constructor(
    private val root: File,
    private val legacyRoot: File? = null,
    private val onRecovery: (Throwable?) -> Unit = {}
) {

    constructor(context: Context) : this(context, true)

    constructor(context: Context, durable: Boolean) : this(
        if (durable) File(context.noBackupFilesDir, DIRECTORY_NAME)
        else File(context.cacheDir, DIRECTORY_NAME),
        if (durable) File(context.cacheDir, DIRECTORY_NAME) else null,
        { RecoveryStore(context.applicationContext).recordRepair("pane_state", it) }
    )

    fun readSession(sessionId: String): FilePaneSession? {
        val file = sessionFile(sessionId) ?: return null
        return readSession(file) ?: legacySessionFile(sessionId)?.let(::readSession)
    }

    private fun readSession(file: File): FilePaneSession? {
        return try {
            val session = read<FilePaneSession>(file) ?: return null
            if (!session.isValid()) {
                recover(file, IllegalArgumentException("Invalid pane session"))
                null
            } else {
                var repaired = false
                val panes = session.panes.map { pane ->
                    try {
                        // Reconstruct a path only; do not stat an offline server or missing folder.
                        pane.intent.extraPath
                        pane
                    } catch (exception: RuntimeException) {
                        repaired = true
                        FilePaneDescriptor(
                            pane.id, Intent(pane.intent).apply { extraPath = Paths.get("/") },
                            path = "/"
                        )
                    }
                }
                if (!repaired) session else {
                    recover(file, IllegalArgumentException("Invalid pane path"))
                    FilePaneSession(panes, session.selectedId, session.nextId, session.version)
                        .also { write(file, it) }
                }
            }
        } catch (exception: RuntimeException) {
            // Parceler lists erase their element type; malformed entries can fail when validated.
            recover(file, exception)
            null
        }
    }

    fun writeSession(sessionId: String, session: FilePaneSession) {
        if (!isValidSessionId(sessionId) || !session.isValid()) {
            Log.w(TAG, "Ignoring invalid pane session write")
            return
        }
        val safeSession = FilePaneSession(panes = session.panes.map { pane ->
            val path = try {
                pane.intent.extraPath
            } catch (exception: RuntimeException) {
                // Incoming intents may not have passed through the persisted-session reader.
                onRecovery(exception)
                return@map FilePaneDescriptor(
                    pane.id, Intent(pane.intent).apply { extraPath = Paths.get("/") }, path = "/"
                )
            }
            val vaultDirectory = path?.vaultResumeDirectory()
            if (vaultDirectory != null) {
                val root = vaultDirectory.physicalVaultLocation
                FilePaneDescriptor(pane.id, intent = FileListActivity.createViewIntent(root), title = root.name,
                    path = root.toUserFriendlyString(), state = null)
            } else FilePaneDescriptor(
                pane.id, pane.intent, pane.title, pane.path, state = null
            )
        }, session.selectedId, session.nextId, session.version)
        write(sessionFile(sessionId)!!, safeSession)
        touchSessionDirectory(sessionId)
    }

    /** The most recently used ordinary launcher session is referenced by a UUID only. */
    fun readLatestSessionId(): String? {
        val file = AtomicFile(File(root, ACTIVE_SESSION_FILE_NAME))
        return try {
            val value = file.openRead().use { input ->
                require(input.available() <= 128) { "Invalid session reference size" }
                input.readBytes().toString(Charsets.US_ASCII).trim()
            }
            value.takeIf(::isValidSessionId).also {
                if (it == null) recover(file.baseFile, IllegalArgumentException("Invalid session reference"))
            }
        } catch (_: IOException) {
            null
        } catch (exception: RuntimeException) {
            recover(file.baseFile, exception)
            null
        }
    }

    fun writeLatestSessionId(sessionId: String) {
        if (!isValidSessionId(sessionId)) {
            return
        }
        val file = AtomicFile(File(root, ACTIVE_SESSION_FILE_NAME))
        val output = try {
            root.mkdirs()
            file.startWrite()
        } catch (exception: IOException) {
            Log.w(TAG, "Failed to start latest pane session write", exception)
            return
        }
        try {
            output.write(sessionId.toByteArray(Charsets.US_ASCII))
            file.finishWrite(output)
        } catch (exception: IOException) {
            file.failWrite(output)
            Log.w(TAG, "Failed to write latest pane session", exception)
        }
    }

    fun readPaneState(sessionId: String, paneId: Long): FileListSavedState? {
        val file = paneStateFile(sessionId, paneId) ?: return null
        val state = readPaneState(file)
            ?: legacyPaneStateFile(sessionId, paneId)?.let { readPaneState(it) }
            ?: return null
        touchSessionDirectory(sessionId)
        return state
    }

    private fun readPaneState(file: File): FileListSavedState? {
        val state = read<FileListSavedState>(file) ?: return null
        return try {
            if (state.isValid()) state else {
                recover(file, IllegalArgumentException("Invalid browsing state"))
                null
            }
        } catch (exception: RuntimeException) {
            recover(file, exception)
            null
        }
    }

    fun quarantinePaneState(sessionId: String, paneId: Long) {
        paneStateFile(sessionId, paneId)?.let(::quarantine)
        legacyPaneStateFile(sessionId, paneId)?.let(::quarantine)
    }

    fun writePaneState(sessionId: String, paneId: Long, state: FileListSavedState) {
        val file = paneStateFile(sessionId, paneId) ?: return
        write(file, state.withoutVaultDetails())
        touchSessionDirectory(sessionId)
    }

    fun deletePaneState(sessionId: String, paneId: Long) {
        paneStateFile(sessionId, paneId)?.let { AtomicFile(it).delete() }
    }

    fun readVaultResume(sessionId: String, paneId: Long): ByteArray? {
        val file = vaultResumeFile(sessionId, paneId) ?: return null
        return try {
            AtomicFile(file).openRead().use { input ->
                val size = input.channel.size()
                if (size !in VaultPaneResume.MIN_BYTES.toLong()..VaultPaneResume.MAX_BYTES.toLong()) return null
                ByteArray(size.toInt()).also { bytes ->
                    java.io.DataInputStream(input).readFully(bytes)
                    if (input.read() != -1) return null
                }
            }
        } catch (_: IOException) {
            null
        }
    }

    fun writeVaultResume(sessionId: String, paneId: Long, encrypted: ByteArray) {
        if (encrypted.size !in VaultPaneResume.MIN_BYTES..VaultPaneResume.MAX_BYTES) return
        val file = vaultResumeFile(sessionId, paneId) ?: return
        writeBytes(file) { encrypted }
        touchSessionDirectory(sessionId)
    }

    fun deleteVaultResume(sessionId: String, paneId: Long) {
        vaultResumeFile(sessionId, paneId)?.let { AtomicFile(it).delete() }
    }

    fun deleteSession(sessionId: String) {
        sessionDirectory(sessionId)?.deleteRecursively()
        legacySessionDirectory(sessionId)?.deleteRecursively()
        if (readLatestSessionId() == sessionId) {
            AtomicFile(File(root, ACTIVE_SESSION_FILE_NAME)).delete()
        }
    }

    /** Removes inactive snapshots left by crashes or sessions abandoned for over a month. */
    fun pruneExpiredSessions(activeSessionId: String, nowMillis: Long = System.currentTimeMillis()) {
        pruneExpiredSessions(root, activeSessionId, nowMillis)
        legacyRoot?.let { pruneExpiredSessions(it, activeSessionId, nowMillis) }
    }

    private fun pruneExpiredSessions(root: File, activeSessionId: String, nowMillis: Long) {
        if (!root.isDirectory) return
        val cutoff = nowMillis - SESSION_MAX_AGE_MILLIS
        root.listFiles()?.forEach { directory ->
            val id = directory.name
            if (id == activeSessionId || !isValidSessionId(id) || !directory.isDirectory) {
                return@forEach
            }
            val latestModified = maxOf(
                directory.lastModified(),
                directory.listFiles()?.maxOfOrNull { it.lastModified() } ?: 0L
            )
            if (latestModified < cutoff) {
                directory.deleteRecursively()
            }
        }
    }

    private fun touchSessionDirectory(sessionId: String) {
        sessionDirectory(sessionId)?.setLastModified(System.currentTimeMillis())
    }

    private fun sessionFile(sessionId: String): File? =
        sessionDirectory(sessionId)?.let { File(it, SESSION_FILE_NAME) }

    private fun legacySessionFile(sessionId: String): File? =
        legacySessionDirectory(sessionId)?.let { File(it, SESSION_FILE_NAME) }

    private fun paneStateFile(sessionId: String, paneId: Long): File? {
        if (paneId < 0) {
            return null
        }
        return sessionDirectory(sessionId)?.let { File(it, "pane-$paneId") }
    }

    private fun legacyPaneStateFile(sessionId: String, paneId: Long): File? {
        if (paneId < 0) return null
        return legacySessionDirectory(sessionId)?.let { File(it, "pane-$paneId") }
    }

    private fun vaultResumeFile(sessionId: String, paneId: Long): File? =
        sessionDirectory(sessionId)?.takeIf { paneId >= 0 }?.let { File(it, "vault-resume-$paneId") }

    private fun sessionDirectory(sessionId: String): File? =
        if (isValidSessionId(sessionId)) File(root, sessionId) else null

    private fun legacySessionDirectory(sessionId: String): File? =
        if (isValidSessionId(sessionId)) legacyRoot?.let { File(it, sessionId) } else null

    private inline fun <reified T : Parcelable> read(file: File): T? {
        val atomicFile = AtomicFile(file)
        return try {
            val bytes = atomicFile.openRead().use {
                require(it.available() <= MAX_STATE_BYTES) { "Pane state is too large" }
                it.readBytes()
            }
            Parcel.obtain().use { parcel ->
                parcel.unmarshall(bytes, 0, bytes.size)
                parcel.setDataPosition(0)
                parcel.readParcelable<Parcelable>(appClassLoader).let { value ->
                    require(value is T) { "Invalid pane state type" }
                    value
                }
            }
        } catch (exception: IOException) {
            if (file.exists() || File(file.path + ".bak").exists()) {
                // A storage error is not evidence of corrupted data. Keep the original for retry.
                Log.w(TAG, "Failed to read pane state (${exception.javaClass.simpleName})")
                onRecovery(exception)
            }
            null
        } catch (exception: RuntimeException) {
            recover(file, exception)
            null
        }
    }

    private fun recover(file: File, exception: RuntimeException) {
        Log.w(TAG, "Recovered invalid pane state (${exception.javaClass.simpleName})")
        try {
            quarantine(file)
        } catch (backupException: RuntimeException) {
            Log.w(TAG, "Could not back up pane state (${backupException.javaClass.simpleName})")
        }
        onRecovery(exception)
    }

    private fun quarantine(file: File) {
        val backupDirectory = File(root, "recovered")
        if (!backupDirectory.isDirectory && !backupDirectory.mkdirs()) return
        val token = UUID.randomUUID().toString()
        for (suffix in listOf("", ".bak", ".new")) {
            val source = File(file.path + suffix)
            if (source.exists()) source.renameTo(File(backupDirectory, "$token-${file.name}$suffix"))
        }
    }

    private fun write(file: File, value: Parcelable) = writeBytes(file) {
        Parcel.obtain().use { parcel ->
            parcel.writeParcelable(value, 0)
            parcel.marshall()
        }
    }

    private fun writeBytes(file: File, bytes: () -> ByteArray) {
        val atomicFile = AtomicFile(file)
        val output = try {
            file.parentFile?.mkdirs()
            atomicFile.startWrite()
        } catch (exception: IOException) {
            Log.w(TAG, "Failed to start pane state write", exception)
            return
        }
        try {
            output.write(bytes())
            atomicFile.finishWrite(output)
        } catch (exception: IOException) {
            atomicFile.failWrite(output)
            Log.w(TAG, "Failed to write pane state", exception)
        } catch (exception: RuntimeException) {
            atomicFile.failWrite(output)
            Log.w(TAG, "Failed to encode pane state", exception)
        }
    }

    companion object {
        private const val TAG = "FilePaneStateStore"
        private const val DIRECTORY_NAME = "file-pane-state"
        private const val SESSION_FILE_NAME = "session"
        private const val ACTIVE_SESSION_FILE_NAME = "active-session"
        private const val MAX_STATE_BYTES = 16 * 1024 * 1024
        private const val SESSION_MAX_AGE_MILLIS = 30L * 24 * 60 * 60 * 1000

        fun newSessionId(): String = UUID.randomUUID().toString()

        fun isValidSessionId(sessionId: String): Boolean = try {
            UUID.fromString(sessionId).toString() == sessionId
        } catch (_: IllegalArgumentException) {
            false
        }
    }
}
