/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.app

import android.content.Context
import android.util.AtomicFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.IOException
import java.util.Collections
import java.util.IdentityHashMap

/** Small, app-private startup diagnostics that do not include exception messages or file paths. */
internal class RecoveryStore(context: Context) {
    private val file = AtomicFile(File(File(context.noBackupFilesDir, DIRECTORY_NAME), FILE_NAME))

    fun recordRepair(component: String, exception: Throwable? = null) = synchronized(PROCESS_LOCK) {
        val current = readState()
        writeState(current.copy(repairNotice = true,
            repairDiagnostic = exception?.let { diagnostic(component, it) }
                ?: sanitizeComponent(component)))
    }

    fun takeRepairNotice(): Boolean = synchronized(PROCESS_LOCK) {
        val current = readState()
        if (!current.repairNotice) return@synchronized false
        writeState(current.copy(repairNotice = false, repairDiagnostic = ""))
        !readState().repairNotice
    }

    fun recordFailure(component: String, throwable: Throwable) = synchronized(PROCESS_LOCK) {
        val current = readState()
        writeState(current.copy(failure = diagnostic(component, throwable)))
    }

    fun readFailure(): String? = synchronized(PROCESS_LOCK) {
        readState().failure.takeIf { it.isNotEmpty() }
    }

    fun clearFailure() = synchronized(PROCESS_LOCK) {
        val current = readState()
        writeState(current.copy(failure = ""))
    }

    private fun readState(): State {
        return try {
            val bytes = file.openRead().use { it.readBoundedBytes() }
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                if (input.readInt() != FORMAT_VERSION) return State()
                val repairNotice = input.readBoolean()
                val repairDiagnostic = input.readBoundedString()
                val failure = input.readBoundedString()
                if (input.available() != 0) State() else State(repairNotice, repairDiagnostic, failure)
            }
        } catch (_: IOException) {
            State()
        } catch (_: RuntimeException) {
            State()
        }
    }

    private fun writeState(state: State) {
        var output: java.io.FileOutputStream? = null
        try {
            file.baseFile.parentFile?.mkdirs()
            output = file.startWrite()
            val stream = DataOutputStream(output)
            stream.writeInt(FORMAT_VERSION)
            stream.writeBoolean(state.repairNotice)
            stream.writeBoundedString(state.repairDiagnostic)
            stream.writeBoundedString(state.failure)
            stream.flush()
            file.finishWrite(output)
            output = null
        } catch (_: IOException) {
            failWrite(output)
        } catch (_: RuntimeException) {
            failWrite(output)
        }
    }

    private fun failWrite(output: java.io.FileOutputStream?) {
        try {
            if (output != null) file.failWrite(output)
        } catch (_: Throwable) {
            // Failure reporting is best-effort and must not replace the original crash.
        }
    }

    private data class State(
        val repairNotice: Boolean = false,
        val repairDiagnostic: String = "",
        val failure: String = ""
    )

    companion object {
        private const val DIRECTORY_NAME = "recovery"
        private const val FILE_NAME = "startup-state"
        private const val FORMAT_VERSION = 1
        private const val MAX_DIAGNOSTIC_LENGTH = 8 * 1024
        private const val MAX_STATE_LENGTH = 32 * 1024
        private const val MAX_CAUSE_DEPTH = 6
        private const val MAX_STACK_FRAMES = 24
        private val PROCESS_LOCK = Any()

        private fun diagnostic(component: String, throwable: Throwable): String = buildString {
            append("Component: ").append(sanitizeComponent(component)).append('\n')
            val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
            var current: Throwable? = throwable
            var depth = 0
            while (current != null && depth < MAX_CAUSE_DEPTH && seen.add(current)) {
                append(if (depth == 0) "Failure: " else "Caused by: ")
                    .append(sanitizeClassName(current.javaClass.name)).append('\n')
                if (depth == 0) {
                    current.stackTrace.take(MAX_STACK_FRAMES).forEach { frame ->
                        append("  at ").append(sanitizeClassName(frame.className)).append('.')
                            .append(sanitizeIdentifier(frame.methodName)).append('(')
                            .append(sanitizeFileName(frame.fileName)).append(':')
                            .append(frame.lineNumber.coerceAtLeast(0)).append(")\n")
                    }
                }
                current = current.cause
                ++depth
            }
        }.take(MAX_DIAGNOSTIC_LENGTH)

        private fun sanitizeComponent(value: String): String =
            value.filter { it.isLetterOrDigit() || it in "._-" }.take(64).ifEmpty { "startup" }

        private fun sanitizeClassName(value: String): String =
            value.filter { it.isLetterOrDigit() || it in "._$" }.take(160).ifEmpty { "Throwable" }

        private fun sanitizeIdentifier(value: String): String =
            value.filter { it.isLetterOrDigit() || it in "._$<>" }.take(100).ifEmpty { "unknown" }

        private fun sanitizeFileName(value: String?): String {
            if (value == null) return "Unknown Source"
            val basename = value.substringAfterLast('/').substringAfterLast('\\')
            return basename.filter { it.isLetterOrDigit() || it in "._-" }.take(100)
                .ifEmpty { "Unknown Source" }
        }

        private fun DataInputStream.readBoundedString(): String {
            val length = readInt()
            if (length !in 0..MAX_DIAGNOSTIC_LENGTH) throw IOException("Invalid recovery data")
            val bytes = ByteArray(length)
            readFully(bytes)
            return bytes.toString(Charsets.UTF_8)
        }

        private fun DataOutputStream.writeBoundedString(value: String) {
            val bytes = value.take(MAX_DIAGNOSTIC_LENGTH).toByteArray(Charsets.UTF_8)
                .take(MAX_DIAGNOSTIC_LENGTH).toByteArray()
            writeInt(bytes.size)
            write(bytes)
        }

        private fun InputStream.readBoundedBytes(): ByteArray {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            var total = 0
            while (true) {
                val count = read(buffer)
                if (count < 0) break
                total += count
                if (total > MAX_STATE_LENGTH) throw IOException("Recovery state is too large")
                output.write(buffer, 0, count)
            }
            return output.toByteArray()
        }
    }
}
