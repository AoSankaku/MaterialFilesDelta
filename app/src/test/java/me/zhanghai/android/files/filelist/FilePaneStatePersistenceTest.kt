/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.os.Bundle
import java.io.File
import java.net.URI
import java.util.ArrayDeque
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class FilePaneStatePersistenceTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Before
    fun installDefaultPathProvider() {
        TestFileSystemProvider.install()
    }

    @Test
    fun savingDefersDiskWorkAndDoesNotShareConsumableScrollSlots() {
        val store = FilePaneStateStore(File(temporaryFolder.root, "panes"))
        val dispatcher = QueuedDispatcher()
        val persistence = FilePaneStatePersistence(store, dispatcher)
        val sessionId = FilePaneStateStore.newSessionId()
        val state = state("original")

        val write = persistence.writePaneState(sessionId, 0L, state)
        assertFalse(write.isCompleted)
        assertNull(store.readPaneState(sessionId, 0L))
        state.trailData.pendingState
        state.trailData.saveScrollState(Bundle().apply { putString("scroll", "newer") })

        dispatcher.runAll()

        assertTrue(write.isCompleted)
        assertEquals("original", scroll(store.readPaneState(sessionId, 0L)!!))
    }

    @Test
    fun readWaitsForEarlierWritesWithoutBlockingTheCaller() {
        val store = FilePaneStateStore(File(temporaryFolder.root, "panes"))
        val dispatcher = QueuedDispatcher()
        val persistence = FilePaneStatePersistence(store, dispatcher)
        val sessionId = FilePaneStateStore.newSessionId()
        persistence.writePaneState(sessionId, 0L, state("first"))
        persistence.writePaneState(sessionId, 0L, state("latest"))
        var restored: FileListSavedState? = null
        val read = CoroutineScope(Dispatchers.Unconfined).launch {
            restored = persistence.readPaneState(sessionId, 0L)
        }

        assertFalse(read.isCompleted)
        assertNull(restored)
        dispatcher.runAll()

        assertTrue(read.isCompleted)
        assertEquals("latest", scroll(restored!!))
    }

    @Test
    fun deletionFollowsQueuedWritesAcrossActivityRecreation() {
        val store = FilePaneStateStore(File(temporaryFolder.root, "panes"))
        val dispatcher = QueuedDispatcher()
        val oldActivity = FilePaneStatePersistence(store, dispatcher)
        val newActivity = FilePaneStatePersistence(store, dispatcher)
        val sessionId = FilePaneStateStore.newSessionId()
        oldActivity.writePaneState(sessionId, 0L, state("old activity"))
        newActivity.writePaneState(sessionId, 0L, state("new activity"))
        val deletion = newActivity.deletePaneState(sessionId, 0L)

        dispatcher.runAll()

        assertTrue(deletion.isCompleted)
        assertNull(store.readPaneState(sessionId, 0L))
    }

    @Test
    fun cancelingAQueuedReadDoesNotCancelDurableWrites() {
        val store = FilePaneStateStore(File(temporaryFolder.root, "panes"))
        val dispatcher = QueuedDispatcher()
        val persistence = FilePaneStatePersistence(store, dispatcher)
        val sessionId = FilePaneStateStore.newSessionId()
        val write = persistence.writePaneState(sessionId, 0L, state("saved"))
        var delivered = false
        val read = CoroutineScope(Dispatchers.Unconfined).launch {
            persistence.readPaneState(sessionId, 0L)
            delivered = true
        }
        read.cancel()

        dispatcher.runAll()

        assertTrue(write.isCompleted)
        assertTrue(read.isCancelled)
        assertFalse(delivered)
        assertEquals("saved", scroll(store.readPaneState(sessionId, 0L)!!))
    }

    private fun state(scroll: String) = FileListSavedState(
        TrailData.of(LinuxFileSystemProvider.getPath(URI.create("file:///folder")))
            .snapshot(Bundle().apply { putString("scroll", scroll) }),
        false, "", false, "", fileItemSetOf(), false, false
    )

    private fun scroll(state: FileListSavedState): String? =
        (state.trailData.pendingState as Bundle).getString("scroll")

    private class QueuedDispatcher : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks.addLast(block)
        }

        fun runAll() {
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
        }
    }
}
