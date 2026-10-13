/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.ContentObserver
import android.database.Cursor
import android.database.CursorWrapper
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.DocumentsContract
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.provider.document.createDocumentTreeRootPath
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.Failure
import me.zhanghai.android.files.util.Loading
import me.zhanghai.android.files.util.Success
import me.zhanghai.android.files.util.valueCompat
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class DocumentFileListLoadingTest {
    private var previousRefreshSetting = false
    private lateinit var previousSortOptions: FileSortOptions

    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
        previousRefreshSetting = Settings.FILE_LIST_REFRESH_ON_PANE_SWITCH.valueCompat
        previousSortOptions = Settings.FILE_LIST_SORT_OPTIONS.valueCompat
        Settings.FILE_LIST_REFRESH_ON_PANE_SWITCH.putValue(false)
    }

    @After
    fun tearDown() {
        Settings.FILE_LIST_REFRESH_ON_PANE_SWITCH.putValue(previousRefreshSetting)
        Settings.FILE_LIST_SORT_OPTIONS.putValue(previousSortOptions)
    }

    @Test
    fun largeDirectoryPublishesBeforeAllColumnCursorCompletes() {
        val entries = (0 until 64).map { index ->
            Entry("file-$index", ROOT_ID, "item-$index.bin", size = index.toLong() + 1)
        }
        val provider = DirectoryProvider(entries).apply { blockAllColumnCursorAfter(16) }
        withProvider(provider) { path ->
            val executor = Executors.newSingleThreadExecutor()
            val liveData = FileListLiveData(path, null, executor)
            try {
                assertTrue(provider.blockEntered.await(5, TimeUnit.SECONDS))
                idleMainLooper()

                val loading = liveData.value as Loading<List<FileItem>>
                val visibleFiles = loading.value.orEmpty()
                assertTrue("The first cursor batch should be visible before its cursor finishes", visibleFiles.isNotEmpty())
                assertNull(FileListCache.get(path))

                provider.releaseBlock()
                awaitWorker(executor)
                idleMainLooper()

                val result = liveData.value as Success<List<FileItem>>
                assertEquals(entries.size, result.value.size)
                assertEquals(entries.size, FileListCache.get(path)?.size)
                assertTrue(provider.allProviderCursorsClosed())
            } finally {
                provider.releaseAll()
                liveData.close()
                shutdown(executor)
            }
        }
    }

    @Test
    fun loadingCursorPreviewIsUpsertedByDocumentIdOnCompletion() {
        val preview = listOf(
            Entry("a", ROOT_ID, "alpha.txt", size = 10),
            Entry("b", ROOT_ID, "before.txt", size = 20)
        )
        val completed = listOf(
            Entry("b", ROOT_ID, "renamed.txt", size = 40),
            Entry("c", ROOT_ID, "charlie.txt", size = 30)
        )
        val provider = DirectoryProvider(preview).apply {
            setLoadingSnapshot(preview, completed)
        }
        withProvider(provider) { path ->
            val executor = Executors.newSingleThreadExecutor()
            val liveData = FileListLiveData(path, null, executor)
            try {
                assertTrue(provider.observerRegistered.await(5, TimeUnit.SECONDS))
                idleMainLooper()
                val loading = liveData.value as Loading<List<FileItem>>
                val previewNames = loading.value.orEmpty().map { it.path.fileName.toString() }

                provider.notifyLoadingCursor()
                awaitWorker(executor)
                idleMainLooper()

                val result = liveData.value as Success<List<FileItem>>
                assertEquals(listOf("renamed.txt", "charlie.txt"), result.value.map { it.path.fileName.toString() })
                assertEquals(listOf(40L, 30L), result.value.map { it.attributes.size() })
                assertEquals(result.value, FileListCache.get(path))
                assertTrue(provider.allProviderCursorsClosed())
                assertEquals(
                    "The preview snapshot should remain visible while the provider reports loading",
                    listOf("alpha.txt", "before.txt"), previewNames
                )
            } finally {
                provider.releaseAll()
                liveData.close()
                shutdown(executor)
            }
        }
    }

    @Test
    fun sizeDescendingSortHintIsPassedToProviderAndOrdersItsFirstBatch() {
        Settings.FILE_LIST_SORT_OPTIONS.putValue(
            FileSortOptions(FileSortOptions.By.SIZE, FileSortOptions.Order.DESCENDING, false)
        )
        val entries = (1L..32L).map { size ->
            Entry("file-$size", ROOT_ID, "item-$size.bin", size = size)
        }
        val provider = DirectoryProvider(entries).apply {
            honorSizeDescendingSort = true
            blockAllColumnCursorAfter(16)
        }
        withProvider(provider) { path ->
            val executor = Executors.newSingleThreadExecutor()
            val liveData = FileListLiveData(path, null, executor)
            try {
                assertTrue(provider.blockEntered.await(5, TimeUnit.SECONDS))
                idleMainLooper()
                val loading = liveData.value as Loading<List<FileItem>>
                val visibleSizes = loading.value.orEmpty().map { it.attributes.size() }

                provider.releaseBlock()
                awaitWorker(executor)
                idleMainLooper()

                assertTrue(
                    "The all-column query should carry a size-descending sort hint",
                    provider.allColumnSortOrders.any { sortOrder ->
                        sortOrder != null && sortOrder.contains(DocumentsContract.Document.COLUMN_SIZE) &&
                            sortOrder.contains("DESC", ignoreCase = true)
                    }
                )
                assertEquals((32L downTo 17L).toList(), visibleSizes)
                assertTrue(provider.allProviderCursorsClosed())
            } finally {
                provider.releaseAll()
                liveData.close()
                shutdown(executor)
            }
        }
    }

    @Test
    fun providerIgnoringSortStillPublishesKnownBatchInApplicationOrder() {
        Settings.FILE_LIST_SORT_OPTIONS.putValue(
            FileSortOptions(FileSortOptions.By.SIZE, FileSortOptions.Order.DESCENDING, false)
        )
        val entries = (1L..32L).map { size ->
            Entry("file-$size", ROOT_ID, "item-$size.bin", size = size)
        }
        val provider = DirectoryProvider(entries).apply { blockAllColumnCursorAfter(16) }
        withProvider(provider) { path ->
            val executor = Executors.newSingleThreadExecutor()
            val liveData = FileListLiveData(path, null, executor)
            try {
                assertTrue(provider.blockEntered.await(5, TimeUnit.SECONDS))
                idleMainLooper()
                val loading = liveData.value as Loading<List<FileItem>>
                val visibleSizes = loading.value.orEmpty().map { it.attributes.size() }

                provider.releaseBlock()
                awaitWorker(executor)
                idleMainLooper()

                assertEquals((16L downTo 1L).toList(), visibleSizes)
                assertTrue(provider.allProviderCursorsClosed())
            } finally {
                provider.releaseAll()
                liveData.close()
                shutdown(executor)
            }
        }
    }

    @Test
    fun closingWhileProviderIsLoadingReleasesCursorAndRejectsLateNotification() {
        val preview = listOf(
            Entry("a", ROOT_ID, "alpha.txt", size = 10),
            Entry("b", ROOT_ID, "bravo.txt", size = 20)
        )
        val provider = DirectoryProvider(preview).apply {
            setLoadingSnapshot(preview, preview)
        }
        withProvider(provider) { path ->
            val executor = Executors.newSingleThreadExecutor()
            val liveData = FileListLiveData(path, null, executor)
            try {
                assertTrue(provider.observerRegistered.await(5, TimeUnit.SECONDS))
                idleMainLooper()
                val stateBeforeClose = liveData.value
                val previewNames = stateBeforeClose!!.value.orEmpty().map { it.path.fileName.toString() }

                liveData.close()
                assertTrue(provider.observerUnregistered.await(5, TimeUnit.SECONDS))
                assertTrue(provider.loadingCursorClosed.await(5, TimeUnit.SECONDS))
                awaitWorker(executor)
                provider.notifyLoadingCursor()
                idleMainLooper()

                assertEquals(listOf("alpha.txt", "bravo.txt"), previewNames)
                assertTrue(provider.allProviderCursorsClosed())
                assertEquals(stateBeforeClose, liveData.value)
                assertNull(FileListCache.get(path))
            } finally {
                provider.releaseAll()
                liveData.close()
                shutdown(executor)
            }
        }
    }

    @Test
    fun queryFailureAfterLoadingPreviewRetainsRowsWithoutCachingPartialList() {
        val preview = listOf(
            Entry("a", ROOT_ID, "alpha.txt", size = 10),
            Entry("b", ROOT_ID, "bravo.txt", size = 20)
        )
        val provider = DirectoryProvider(preview).apply {
            setLoadingSnapshot(preview, null)
            failAfterLoading = true
        }
        withProvider(provider) { path ->
            val executor = Executors.newSingleThreadExecutor()
            val liveData = FileListLiveData(path, null, executor)
            try {
                assertTrue(provider.observerRegistered.await(5, TimeUnit.SECONDS))
                idleMainLooper()
                val loading = liveData.value as Loading<List<FileItem>>
                val previewNames = loading.value.orEmpty().map { it.path.fileName.toString() }

                provider.notifyLoadingCursor()
                awaitWorker(executor)
                idleMainLooper()

                val result = liveData.value as Failure<List<FileItem>>
                assertEquals(listOf("alpha.txt", "bravo.txt"), result.value?.map { it.path.fileName.toString() })
                assertNull(FileListCache.get(path))
                assertTrue(provider.allProviderCursorsClosed())
                assertEquals(listOf("alpha.txt", "bravo.txt"), previewNames)
            } finally {
                provider.releaseAll()
                liveData.close()
                shutdown(executor)
            }
        }
    }

    private fun withProvider(provider: DirectoryProvider, block: (java8.nio.file.Path) -> Unit) {
        val authority = "document.filelist.test.${UUID.randomUUID()}"
        provider.attachInfo(RuntimeEnvironment.getApplication(), ProviderInfo().apply {
            this.authority = authority
            exported = true
            grantUriPermissions = true
        })
        ShadowContentResolver.registerProviderInternal(authority, provider)
        val path = DocumentsContract.buildTreeDocumentUri(authority, ROOT_ID)
            .createDocumentTreeRootPath()
        try {
            block(path)
        } finally {
            provider.releaseAll()
            path.fileSystem.close()
            provider.shutdown()
        }
    }

    private fun awaitWorker(executor: ExecutorService) {
        executor.submit {}.get(5, TimeUnit.SECONDS)
    }

    private fun shutdown(executor: ExecutorService) {
        executor.shutdownNow()
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
    }

    private fun idleMainLooper() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    private data class Entry(
        val id: String,
        val parentId: String?,
        val name: String,
        val size: Long = 0,
        val isDirectory: Boolean = false
    )

    private class DirectoryProvider(private val initialEntries: List<Entry>) : ContentProvider() {
        private val allColumnQueryCount = AtomicInteger()
        private val cursors = mutableListOf<TrackedCursor>()

        val allColumnSortOrders = mutableListOf<String?>()
        val observerRegistered = CountDownLatch(1)
        val observerUnregistered = CountDownLatch(1)
        val loadingCursorClosed = CountDownLatch(1)
        val blockEntered = CountDownLatch(1)
        private var blockRelease: CountDownLatch? = null
        private var blockAfterRows: Int? = null
        private var loadingEntries: List<Entry>? = null
        private var completedEntries: List<Entry>? = null
        private var loadingCursor: TrackedCursor? = null

        @Volatile
        var failAfterLoading = false

        @Volatile
        var honorSizeDescendingSort = false

        override fun onCreate() = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            val documentId = DocumentsContract.getDocumentId(uri)
            val isChildren = uri.lastPathSegment == "children"
            if (!isChildren) {
                return trackedCursor(entriesForDocument(documentId), projection)
            }
            val children = entriesForChildren(documentId)
            if (projection != null) return trackedCursor(children, projection)

            allColumnSortOrders += sortOrder
            val queryIndex = allColumnQueryCount.getAndIncrement()
            if (queryIndex > 0 && failAfterLoading) {
                throw IllegalStateException("The completed directory query failed")
            }
            if (queryIndex == 0 && loadingEntries != null) {
                return trackedCursor(
                    loadingEntries!!, null, extraLoading = true
                ).also { loadingCursor = it }
            }

            val entries = completedEntries ?: children
            val orderedEntries = if (
                honorSizeDescendingSort && sortOrder?.contains(
                    DocumentsContract.Document.COLUMN_SIZE
                ) == true && sortOrder.contains("DESC", ignoreCase = true)
            ) {
                entries.sortedByDescending { it.size }
            } else {
                entries
            }
            val gateAfter = if (queryIndex == 0) blockAfterRows else null
            return trackedCursor(orderedEntries, null, gateAfterRows = gateAfter)
        }

        fun blockAllColumnCursorAfter(rowCount: Int) {
            blockAfterRows = rowCount
            blockRelease = CountDownLatch(1)
        }

        fun setLoadingSnapshot(preview: List<Entry>, completed: List<Entry>?) {
            loadingEntries = preview
            completedEntries = completed
        }

        fun releaseBlock() {
            blockRelease?.countDown()
        }

        fun notifyLoadingCursor() {
            loadingCursor?.notifyRegisteredObservers()
        }

        fun releaseAll() {
            releaseBlock()
            notifyLoadingCursor()
        }

        fun allProviderCursorsClosed(): Boolean = synchronized(cursors) {
            cursors.all { it.wasClosed }
        }

        override fun shutdown() {
            releaseAll()
        }

        private fun entriesForDocument(documentId: String): List<Entry> = if (documentId == ROOT_ID) {
            listOf(Entry(ROOT_ID, null, "SD card", isDirectory = true))
        } else {
            initialEntries.filter { it.id == documentId && it.parentId == null }
        }

        private fun entriesForChildren(documentId: String): List<Entry> =
            initialEntries.filter { it.parentId == documentId }

        private fun trackedCursor(
            entries: List<Entry>,
            projection: Array<out String>?,
            extraLoading: Boolean = false,
            gateAfterRows: Int? = null
        ): TrackedCursor {
            val columns = projection?.map { it }?.toTypedArray() ?: DOCUMENT_COLUMNS
            val cursor = MatrixCursor(columns)
            entries.forEach { entry ->
                cursor.addRow(columns.map<String, Any?> { column ->
                    when (column) {
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID -> entry.id
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME -> entry.name
                        DocumentsContract.Document.COLUMN_MIME_TYPE -> if (entry.isDirectory) {
                            DocumentsContract.Document.MIME_TYPE_DIR
                        } else {
                            "application/octet-stream"
                        }
                        DocumentsContract.Document.COLUMN_SIZE -> entry.size
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED -> 0L
                        DocumentsContract.Document.COLUMN_FLAGS -> 0
                        else -> null
                    }
                }.toTypedArray())
            }
            return TrackedCursor(
                cursor,
                extraLoading,
                if (gateAfterRows != null) blockEntered else null,
                if (gateAfterRows != null) blockRelease else null,
                gateAfterRows,
                if (extraLoading) observerRegistered else null,
                if (extraLoading) observerUnregistered else null,
                if (extraLoading) loadingCursorClosed else null
            ).also { tracked ->
                synchronized(cursors) { cursors += tracked }
            }
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
            throw UnsupportedOperationException()
        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?
        ): Int = throw UnsupportedOperationException()

        private companion object {
            val DOCUMENT_COLUMNS = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_FLAGS
            )
        }
    }

    private class TrackedCursor(
        cursor: Cursor,
        private val extraLoading: Boolean,
        private val gateEntered: CountDownLatch?,
        private val gateRelease: CountDownLatch?,
        private val gateAfterRows: Int?,
        private val observerRegistered: CountDownLatch?,
        private val observerUnregistered: CountDownLatch?,
        private val cursorClosedSignal: CountDownLatch?
    ) : CursorWrapper(cursor) {
        private val observers = mutableListOf<ContentObserver>()
        private var movedRows = 0
        private var enteredGate = false
        val closed = CountDownLatch(1)

        val wasClosed: Boolean
            get() = closed.count == 0L

        override fun moveToNext(): Boolean {
            if (!enteredGate && gateAfterRows != null && movedRows == gateAfterRows) {
                enteredGate = true
                gateEntered?.countDown()
                if (gateRelease?.await(10, TimeUnit.SECONDS) == false) {
                    throw IllegalStateException("Timed out waiting to release the document cursor")
                }
            }
            val hasNext = super.moveToNext()
            if (hasNext) ++movedRows
            return hasNext
        }

        override fun getExtras(): Bundle = if (extraLoading) {
            Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
        } else {
            super.getExtras()
        }

        override fun registerContentObserver(observer: ContentObserver) {
            synchronized(observers) { observers += observer }
            observerRegistered?.countDown()
        }

        override fun unregisterContentObserver(observer: ContentObserver) {
            synchronized(observers) {
                observers.remove(observer)
                if (observers.isEmpty()) observerUnregistered?.countDown()
            }
        }

        fun notifyRegisteredObservers() {
            val currentObservers = synchronized(observers) { observers.toList() }
            currentObservers.forEach { it.onChange(false) }
        }

        override fun close() {
            try {
                super.close()
            } finally {
                closed.countDown()
                if (extraLoading && synchronized(observers) { observers.isEmpty() }) {
                    observerUnregistered?.countDown()
                }
                cursorClosedSignal?.countDown()
            }
        }
    }

    private companion object {
        const val ROOT_ID = "sd-card"
    }
}
