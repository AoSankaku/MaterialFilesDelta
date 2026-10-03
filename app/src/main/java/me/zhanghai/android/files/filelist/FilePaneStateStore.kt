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
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.zhanghai.android.files.app.appClassLoader
import me.zhanghai.android.files.util.ParcelableListParceler
import me.zhanghai.android.files.util.ParcelableState
import me.zhanghai.android.files.util.use
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.cryptomator.isCryptomatorPath
import me.zhanghai.android.files.cryptomator.cryptomatorVaultRoot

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
    private val legacyRoot: File? = null
) {

    constructor(context: Context) : this(context, true)

    constructor(context: Context, durable: Boolean) : this(
        if (durable) File(context.noBackupFilesDir, DIRECTORY_NAME)
        else File(context.cacheDir, DIRECTORY_NAME),
        if (durable) File(context.cacheDir, DIRECTORY_NAME) else null
    )

    fun readSession(sessionId: String): FilePaneSession? {
        val file = sessionFile(sessionId) ?: return null
        return readSession(file) ?: legacySessionFile(sessionId)?.let(::readSession)
    }

    private fun readSession(file: File): FilePaneSession? {
        return try {
            val session = read<FilePaneSession>(file) ?: return null
            if (!session.isValid()) {
                Log.w(TAG, "Ignoring invalid pane session")
                null
            } else {
                session
            }
        } catch (exception: RuntimeException) {
            // Parceler lists erase their element type; malformed entries can fail when validated.
            Log.w(TAG, "Failed to validate pane session", exception)
            null
        }
    }

    fun writeSession(sessionId: String, session: FilePaneSession) {
        if (!isValidSessionId(sessionId) || !session.isValid()) {
            Log.w(TAG, "Ignoring invalid pane session write")
            return
        }
        val safeSession = FilePaneSession(panes = session.panes.map { pane ->
            val path = pane.intent.extraPath
            if (path?.isCryptomatorPath == true) {
                val root = path.cryptomatorVaultRoot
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
                input.readBytes().toString(Charsets.US_ASCII).trim()
            }
            value.takeIf(::isValidSessionId)
        } catch (_: IOException) {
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
        val state = read<FileListSavedState>(file)
            ?: legacyPaneStateFile(sessionId, paneId)?.let { read<FileListSavedState>(it) }
            ?: return null
        touchSessionDirectory(sessionId)
        return state
    }

    fun writePaneState(sessionId: String, paneId: Long, state: FileListSavedState) {
        if (state.containsCryptomatorState) {
            deletePaneState(sessionId, paneId)
            return
        }
        val file = paneStateFile(sessionId, paneId) ?: return
        write(file, state)
        touchSessionDirectory(sessionId)
    }

    fun deletePaneState(sessionId: String, paneId: Long) {
        paneStateFile(sessionId, paneId)?.let { AtomicFile(it).delete() }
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

    private fun sessionDirectory(sessionId: String): File? =
        if (isValidSessionId(sessionId)) File(root, sessionId) else null

    private fun legacySessionDirectory(sessionId: String): File? =
        if (isValidSessionId(sessionId)) legacyRoot?.let { File(it, sessionId) } else null

    private inline fun <reified T : Parcelable> read(file: File): T? {
        val atomicFile = AtomicFile(file)
        return try {
            val bytes = atomicFile.openRead().use { it.readBytes() }
            Parcel.obtain().use { parcel ->
                parcel.unmarshall(bytes, 0, bytes.size)
                parcel.setDataPosition(0)
                parcel.readParcelable<Parcelable>(appClassLoader) as? T
            }
        } catch (exception: IOException) {
            if (file.exists() || File(file.path + ".bak").exists()) {
                Log.w(TAG, "Failed to read pane state", exception)
            }
            null
        } catch (exception: RuntimeException) {
            Log.w(TAG, "Failed to decode pane state", exception)
            null
        }
    }

    private fun write(file: File, value: Parcelable) {
        val atomicFile = AtomicFile(file)
        val output = try {
            file.parentFile?.mkdirs()
            atomicFile.startWrite()
        } catch (exception: IOException) {
            Log.w(TAG, "Failed to start pane state write", exception)
            return
        }
        try {
            val bytes = Parcel.obtain().use { parcel ->
                parcel.writeParcelable(value, 0)
                parcel.marshall()
            }
            output.write(bytes)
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
        private const val SESSION_MAX_AGE_MILLIS = 30L * 24 * 60 * 60 * 1000

        fun newSessionId(): String = UUID.randomUUID().toString()

        fun isValidSessionId(sessionId: String): Boolean = try {
            UUID.fromString(sessionId).toString() == sessionId
        } catch (_: IllegalArgumentException) {
            false
        }
    }
}
