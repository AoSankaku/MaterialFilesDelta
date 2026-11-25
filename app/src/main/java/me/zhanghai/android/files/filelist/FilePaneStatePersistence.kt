/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Serializes pane I/O across activity recreation, without waiting for disk on the UI thread. */
internal class FilePaneStatePersistence(
    private val store: FilePaneStateStore,
    private val dispatcher: CoroutineDispatcher = paneIoDispatcher
) {
    // Writes must finish even when their activity is destroyed. The process owns this work;
    // a single dispatcher also keeps a queued write from resurrecting a deleted pane.
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    suspend fun readPaneState(sessionId: String, paneId: Long): FileListSavedState? =
        withContext(dispatcher) { store.readPaneState(sessionId, paneId) }

    fun writePaneState(sessionId: String, paneId: Long, state: FileListSavedState) =
        state.withoutVaultDetails().snapshotForPersistence().let { snapshot ->
            scope.launch { store.writePaneState(sessionId, paneId, snapshot) }
        }

    suspend fun readVaultResume(sessionId: String, paneId: Long): ByteArray? =
        withContext(dispatcher) { store.readVaultResume(sessionId, paneId) }

    fun writeVaultResume(sessionId: String, paneId: Long, encrypted: ByteArray) =
        scope.launch { store.writeVaultResume(sessionId, paneId, encrypted) }

    fun deleteVaultResume(sessionId: String, paneId: Long) =
        scope.launch { store.deleteVaultResume(sessionId, paneId) }

    fun deletePaneState(sessionId: String, paneId: Long) =
        scope.launch { store.deletePaneState(sessionId, paneId) }

    fun quarantinePaneState(sessionId: String, paneId: Long) =
        scope.launch { store.quarantinePaneState(sessionId, paneId) }

    fun deleteSession(sessionId: String) =
        scope.launch { store.deleteSession(sessionId) }

    fun pruneExpiredSessions(activeSessionId: String) =
        scope.launch { store.pruneExpiredSessions(activeSessionId) }

    companion object {
        private val paneIoDispatcher = ThreadPoolExecutor(
            0, 1, 30L, TimeUnit.SECONDS, LinkedBlockingQueue()
        ) { runnable ->
            Thread(runnable, "FilePaneState").apply { isDaemon = true }
        }.asCoroutineDispatcher()
    }
}

private fun FileListSavedState.snapshotForPersistence() = FileListSavedState(
    trailData.snapshot(), isSearching, searchQuery, isSearchViewExpanded, searchViewQuery,
    fileItemSetOf().apply { addAll(selectedFiles) }, isStorageAccessRequested,
    isNotificationPermissionRequested, isShowingRecentFiles, recentLayoutState
)
