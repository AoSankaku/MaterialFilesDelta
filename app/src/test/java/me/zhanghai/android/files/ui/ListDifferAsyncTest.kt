/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.ui

import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListUpdateCallback
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ListDifferAsyncTest {
    @Test
    fun preparationAndDiffRunOffCommitDispatcherAndOnlyLatestRequestCommits() = runBlocking {
        val commitDispatcher = Executors.newSingleThreadExecutor {
            Thread(it, "list-differ-ui")
        }.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val events = mutableListOf<String>()
            val committedList = AtomicReference<List<Item>?>(null)
            val prepareThread = AtomicReference<String>()
            val commitThread = AtomicReference<String>()
            val differ = ListDiffer(UpdateRecorder(events), ITEM_CALLBACK)
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val staleJob = differ.submitList(
                scope, commitDispatcher,
                prepare = {
                    prepareThread.set(Thread.currentThread().name)
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                    listOf(Item("stale", "stale"))
                },
                beforeDispatch = { committedList.set(it) },
                onCommitted = {
                    commitThread.set(Thread.currentThread().name)
                    events.add("stale-commit")
                }
            )
            withTimeout(5_000) { firstStarted.await() }

            val latestJob = differ.submitList(
                scope, commitDispatcher,
                prepare = { listOf(Item("latest", "current")) },
                beforeDispatch = { committedList.set(it) },
                onCommitted = {
                    commitThread.set(Thread.currentThread().name)
                    events.add("commit")
                }
            )
            joinAll(staleJob, latestJob)

            assertEquals(listOf(Item("latest", "current")), differ.list)
            assertEquals(differ.list, committedList.get())
            assertNotEquals(prepareThread.get(), commitThread.get())
            assertTrue(commitThread.get().contains("list-differ-ui"))
            assertEquals(listOf("insert", "commit"), events)
        } finally {
            scope.cancel()
            commitDispatcher.close()
        }
    }

    @Test
    fun synchronousClearInvalidatesAnInFlightSubmission() = runBlocking {
        val commitDispatcher = Executors.newSingleThreadExecutor {
            Thread(it, "list-differ-ui")
        }.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val events = mutableListOf<String>()
            val differ = ListDiffer(UpdateRecorder(events), ITEM_CALLBACK)
            differ.list = listOf(Item("old", "old"))
            val prepareStarted = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val staleJob = differ.submitList(
                scope, commitDispatcher,
                prepare = {
                    prepareStarted.complete(Unit)
                    gate.await()
                    listOf(Item("stale", "stale"))
                },
                beforeDispatch = {},
                onCommitted = { events.add("stale-commit") }
            )
            withTimeout(5_000) { prepareStarted.await() }

            differ.list = emptyList()
            staleJob.join()

            assertTrue(differ.list.isEmpty())
            assertTrue("stale-commit" !in events)
            assertEquals("remove", events.last())
        } finally {
            scope.cancel()
            commitDispatcher.close()
        }
    }

    @Test
    fun changedContentPayloadCanDispatchAfterWorkerDiffCompletes() = runBlocking {
        val commitDispatcher = Executors.newSingleThreadExecutor {
            Thread(it, "list-differ-ui")
        }.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val events = mutableListOf<String>()
            val differ = ListDiffer(UpdateRecorder(events), ITEM_CALLBACK)
            differ.list = listOf(Item("same", "old"))
            events.clear()

            differ.submitList(
                scope, commitDispatcher,
                prepare = { listOf(Item("same", "new")) },
                beforeDispatch = {},
                onCommitted = { events.add("commit") }
            ).join()

            assertEquals(listOf(Item("same", "new")), differ.list)
            assertEquals(listOf("change", "commit"), events)
        } finally {
            scope.cancel()
            commitDispatcher.close()
        }
    }

    private data class Item(val id: String, val value: String)

    private class UpdateRecorder(private val events: MutableList<String>) : ListUpdateCallback {
        override fun onInserted(position: Int, count: Int) {
            events.add("insert")
        }

        override fun onRemoved(position: Int, count: Int) {
            events.add("remove")
        }

        override fun onMoved(fromPosition: Int, toPosition: Int) {
            events.add("move")
        }

        override fun onChanged(position: Int, count: Int, payload: Any?) {
            events.add("change")
        }
    }

    companion object {
        private val ITEM_CALLBACK = object : DiffUtil.ItemCallback<Item>() {
            override fun areItemsTheSame(oldItem: Item, newItem: Item): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: Item, newItem: Item): Boolean =
                oldItem == newItem

            override fun getChangePayload(oldItem: Item, newItem: Item): Any = "changed"
        }
    }
}
