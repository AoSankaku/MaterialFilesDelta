/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.CursorWrapper
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import android.provider.DocumentsContract
import java8.nio.file.Files
import java8.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.provider.common.FileChangeNotifications
import me.zhanghai.android.files.provider.common.lastModifiedTimeOrNull
import me.zhanghai.android.files.provider.document.createDocumentTreeRootPath
import me.zhanghai.android.files.settings.PathSettings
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
        Settings.FILE_LIST_SORT_OPTIONS.putValue(
            FileSortOptions(FileSortOptions.By.NAME, FileSortOptions.Order.ASCENDING, false)
        )
    }

    @After
    fun tearDown() {
        Settings.FILE_LIST_REFRESH_ON_PANE_SWITCH.putValue(previousRefreshSetting)
        Settings.FILE_LIST_SORT_OPTIONS.putValue(previousSortOptions)
    }

    @Test
    fun documentDetailsAndDirectoryListingDistinguishMissingDatesFromEpoch() {
        val children = listOf(
            Entry("unknown", ROOT_ID, "unknown.txt", lastModifiedMillis = null),
            Entry("epoch", ROOT_ID, "epoch.txt", lastModifiedMillis = 0)
        )
        val expectedDates = children.associate { it.name to it.lastModifiedMillis }
        val documentRows = children.map { it.copy(parentId = null) }
        withProvider(DirectoryProvider(children + documentRows)) { directory ->
            val directDates = children.associate { child ->
                val attributes = Files.readAttributes(
                    directory.resolve(child.name), BasicFileAttributes::class.java
                )
                child.name to attributes.lastModifiedTimeOrNull?.toMillis()
            }
            assertEquals(expectedDates, directDates)

            val items = mutableListOf<FileItem>()
            DocumentFileListLoader(Settings.FILE_LIST_SORT_OPTIONS.valueCompat).load(
                directory, CancellationSignal(), items, {}, {}
            )
            assertEquals(expectedDates, items.associate {
                it.path.fileName.toString() to it.attributes.lastModifiedTimeOrNull?.toMillis()
            })
        }
    }

    @Test
    fun directoriesFirstWaitsForCursorOrderThenStreamsSortedClassification() {
        Settings.FILE_LIST_SORT_OPTIONS.putValue(
            FileSortOptions(FileSortOptions.By.NAME, FileSortOptions.Order.ASCENDING, true)
        )
        val files = (0 until 16).map { index ->
            Entry("file-$index", ROOT_ID, "file-$index.bin")
        }
        val directories = (16 downTo 0).map { index ->
            val name = "folder-${index.toString().padStart(2, '0')}"
            Entry("dir-$index", ROOT_ID, name, isDirectory = true)
        }
        val provider = DirectoryProvider(files + directories).apply {
            blockAllColumnCursorAfter(16)
            blockDirectoryChecks("dir-16")
        }
        withProvider(provider) { path ->
            val executor = newExecutor(provider)
            val liveData = FileListLiveData(path, null, executor)
            try {
                assertTrue(provider.blockEntered.await(5, TimeUnit.SECONDS))
                idleMainLooper()
                assertTrue(
                    "Files must wait until later folders have been discovered",
                    (liveData.value as Loading<List<FileItem>>).value.isNullOrEmpty()
                )

                provider.releaseBlock()
                assertTrue(provider.directoryCheckEntered.await(5, TimeUnit.SECONDS))
                idleMainLooper()
                val prefix = (liveData.value as Loading<List<FileItem>>).value.orEmpty()
                assertEquals(
                    "Sorted folders should stream before all vault checks finish",
                    (0 until 16).map { "folder-${it.toString().padStart(2, '0')}" },
                    prefix.map { it.path.fileName.toString() }
                )
                assertNull(FileListCache.get(path))

                provider.releaseDirectoryChecks()
                awaitWorker(executor)
                idleMainLooper()
                val result = liveData.value as Success<List<FileItem>>
                assertEquals(prefix, result.value.take(prefix.size))
                assertEquals(17, result.value.takeWhile { it.attributes.isDirectory }.size)
                assertEquals(files.size + directories.size, result.value.size)
                assertEquals(result.value, FileListCache.get(path))
                assertTrue(provider.allProviderCursorsClosed())
            } finally {
                provider.releaseAll()
                liveData.close()
                shutdown(executor)
            }
        }
    }

    @Test
    fun directoriesFirstWaitsForCompleteSnapshotBeforePublishingRows() {
        Settings.FILE_LIST_SORT_OPTIONS.putValue(
            FileSortOptions(FileSortOptions.By.NAME, FileSortOptions.Order.ASCENDING, true)
        )
        val preview = (0 until 16).map { index ->
            Entry("file-$index", ROOT_ID, "file-$index.bin")
        } + Entry("dir-z", ROOT_ID, "z-folder", isDirectory = true)
        val completed = preview + Entry("dir-a", ROOT_ID, "a-folder", isDirectory = true)
        val provider = DirectoryProvider(completed).apply {
            setLoadingSnapshot(preview, completed)
        }
        withProvider(provider) { path ->
            val executor = newExecutor(provider)
            val liveData = FileListLiveData(path, null, executor)
            try {
                awaitLoadingSnapshotWaiting(provider)
                idleMainLooper()
                assertTrue(
                    "An incomplete snapshot cannot establish the first folder",
                    (liveData.value as Loading<List<FileItem>>).value.isNullOrEmpty()
                )
                assertNull(FileListCache.get(path))

                provider.notifyChildrenChanged()
                awaitWorker(executor)
                idleMainLooper()
                val result = liveData.value as Success<List<FileItem>>
                assertEquals(
                    listOf("a-folder", "z-folder"),
                    result.value.take(2).map { it.path.fileName.toString() }
                )
                assertEquals(completed.size, result.value.size)
                assertTrue(provider.allProviderCursorsClosed())
            } finally {
                liveData.close()
                provider.releaseAll()
                shutdown(executor)
            }
        }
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
    fun forcedLoadingSnapshotReplacesQueuedProgressWithAllPreviewRows() {
        val preview = (0 until 32).map { index ->
            Entry("file-$index", ROOT_ID, "item-$index.bin", size = index.toLong())
        }
        val provider = DirectoryProvider(preview).apply {
            setLoadingSnapshot(preview, preview)
        }
        withProvider(provider) { path ->
            val executor = newExecutor(provider)
            val liveData = FileListLiveData(path, null, executor)
            try {
                assertTrue(provider.observerRegistered.await(5, TimeUnit.SECONDS))
                awaitLoadingSnapshotWaiting(provider)
                idleMainLooper()

                val loading = liveData.value as Loading<List<FileItem>>
                assertEquals("All 32 rows from the loading snapshot should be shown", 32, loading.value?.size)
                assertNull(FileListCache.get(path))
            } finally {
                liveData.close()
                provider.releaseAll()
                shutdown(executor)
            }
        }
    }

    @Test
    fun cumulativeLoadingSnapshotsReuseUnchangedDirectoryClassification() {
        val firstSnapshot = listOf(Entry("dir-a", ROOT_ID, "folder-a", isDirectory = true))
        val secondSnapshot = firstSnapshot +
            Entry("dir-b", ROOT_ID, "folder-b", isDirectory = true)
        val provider = DirectoryProvider(secondSnapshot).apply {
            setLoadingSnapshots(listOf(firstSnapshot, secondSnapshot), secondSnapshot)
        }
        withProvider(provider) { path ->
            val executor = newExecutor(provider)
            val liveData = FileListLiveData(path, null, executor)
            try {
                assertTrue(provider.observerRegistered.await(5, TimeUnit.SECONDS))
                awaitLoadingSnapshotWaiting(provider)
                idleMainLooper()
                assertEquals(
                    listOf("folder-a"),
                    (liveData.value as Loading<List<FileItem>>).value
                        ?.map { it.path.fileName.toString() }
                )
                val firstDirectoryChecks = provider.childListQueryCount("dir-a")
                assertTrue("Directory classification should query its marker children", firstDirectoryChecks > 0)

                provider.notifyChildrenChanged()
                awaitLoadingSnapshotWaiting(provider, snapshotIndex = 1)
                idleMainLooper()
                assertEquals(
                    listOf("folder-a", "folder-b"),
                    (liveData.value as Loading<List<FileItem>>).value
                        ?.map { it.path.fileName.toString() }
                )
                assertEquals(firstDirectoryChecks, provider.childListQueryCount("dir-a"))

                provider.notifyChildrenChanged()
                awaitWorker(executor)
                idleMainLooper()

                val result = liveData.value as Success<List<FileItem>>
                assertEquals(listOf("folder-a", "folder-b"), result.value.map { it.path.fileName.toString() })
                assertEquals(firstDirectoryChecks, provider.childListQueryCount("dir-a"))
                assertEquals(result.value, FileListCache.get(path))
                assertTrue(provider.allProviderCursorsClosed())
            } finally {
                liveData.close()
                provider.releaseAll()
                shutdown(executor)
            }
        }
    }

    @Test
    fun loadingCursorPreviewIsUpsertedByDocumentIdOnCompletion() {
        Settings.FILE_LIST_SORT_OPTIONS.putValue(
            FileSortOptions(FileSortOptions.By.NAME, FileSortOptions.Order.ASCENDING, false)
        )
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
            val executor = newExecutor(provider)
            val liveData = FileListLiveData(path, null, executor)
            try {
                assertTrue(provider.observerRegistered.await(5, TimeUnit.SECONDS))
                awaitLoadingSnapshotWaiting(provider)
                idleMainLooper()
                val loading = liveData.value as Loading<List<FileItem>>
                val previewNames = loading.value.orEmpty().map { it.path.fileName.toString() }

                provider.notifyChildrenChanged()
                awaitWorker(executor)
                idleMainLooper()

                val result = liveData.value as Success<List<FileItem>>
                assertEquals(listOf("charlie.txt", "renamed.txt"), result.value.map { it.path.fileName.toString() })
                assertEquals(listOf(30L, 40L), result.value.map { it.attributes.size() })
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
            val executor = newExecutor(provider)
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
    fun pathSpecificSortOverridesGlobalSortAndKeepsDirectoriesFirst() {
        Settings.FILE_LIST_SORT_OPTIONS.putValue(
            FileSortOptions(FileSortOptions.By.NAME, FileSortOptions.Order.ASCENDING, false)
        )
        val entries = listOf(
            Entry("large", ROOT_ID, "a-large.bin", size = 100),
            Entry("directory", ROOT_ID, "z-directory", size = 1, isDirectory = true),
            Entry("medium", ROOT_ID, "m-medium.bin", size = 50)
        )
        val provider = DirectoryProvider(entries)
        withProvider(provider) { path ->
            val pathSortOptions = PathSettings.getFileListSortOptions(path)
            val previousPathSortOptions = pathSortOptions.valueCompat
            pathSortOptions.putValue(
                FileSortOptions(FileSortOptions.By.SIZE, FileSortOptions.Order.DESCENDING, true)
            )
            val executor = Executors.newSingleThreadExecutor()
            val liveData = FileListLiveData(path, null, executor)
            try {
                awaitWorker(executor)
                idleMainLooper()

                val state = liveData.value
                if (state is Failure) {
                    throw AssertionError("Directory listing failed", state.throwable)
                }
                val result = state as Success<List<FileItem>>
                assertEquals(
                    listOf("z-directory", "a-large.bin", "m-medium.bin"),
                    result.value.map { it.path.fileName.toString() }
                )
            } finally {
                liveData.close()
                shutdown(executor)
                pathSortOptions.putValue(previousPathSortOptions)
            }
        }
    }

    @Test
    fun appMutationCancelsLoadingCursorAndCoalescesOneFreshRead() {
        val preview = listOf(
            Entry("a", ROOT_ID, "alpha.txt", size = 10),
            Entry("b", ROOT_ID, "bravo.txt", size = 20)
        )
        val completed = listOf(
            Entry("a", ROOT_ID, "alpha.txt", size = 10),
            Entry("b", ROOT_ID, "bravo.txt", size = 20),
            Entry("c", ROOT_ID, "charlie.txt", size = 30)
        )
        val provider = DirectoryProvider(preview).apply {
            setLoadingSnapshot(preview, completed)
        }
        withProvider(provider) { path ->
            val executor = newExecutor(provider)
            val liveData = FileListLiveData(path, null, executor)
            try {
                assertTrue(provider.observerRegistered.await(5, TimeUnit.SECONDS))
                awaitLoadingSnapshotWaiting(provider)
                idleMainLooper()
                assertEquals(
                    listOf("alpha.txt", "bravo.txt"),
                    (liveData.value as Loading<List<FileItem>>).value
                        ?.map { it.path.fileName.toString() }
                )

                repeat(3) { FileChangeNotifications.changed(path) }
                idleMainLooper()

                assertTrue("The mutation should trigger a fresh listing", provider.secondAllColumnQuery.await(5, TimeUnit.SECONDS))
                assertEquals("The canceled waiter should be replaced by one observer", 1, provider.activeObserverCount())
                awaitWorker(executor)
                idleMainLooper()

                val result = liveData.value as Success<List<FileItem>>
                assertEquals(2, provider.allColumnQueryCount)
                assertEquals(
                    listOf("alpha.txt", "bravo.txt", "charlie.txt"),
                    result.value.map { it.path.fileName.toString() }
                )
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
            val executor = newExecutor(provider)
            val liveData = FileListLiveData(path, null, executor)
            try {
                assertTrue(provider.observerRegistered.await(5, TimeUnit.SECONDS))
                awaitLoadingSnapshotWaiting(provider)
                idleMainLooper()
                val stateBeforeClose = liveData.value
                val previewNames = stateBeforeClose!!.value.orEmpty().map { it.path.fileName.toString() }

                liveData.close()
                awaitWorker(executor)
                assertEquals(0, provider.activeObserverCount())
                assertTrue(provider.loadingCursorClosed.await(5, TimeUnit.SECONDS))
                provider.notifyChildrenChanged()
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
            val executor = newExecutor(provider)
            val liveData = FileListLiveData(path, null, executor)
            try {
                assertTrue(provider.observerRegistered.await(5, TimeUnit.SECONDS))
                awaitLoadingSnapshotWaiting(provider)
                idleMainLooper()
                val loading = liveData.value as Loading<List<FileItem>>
                val previewNames = loading.value.orEmpty().map { it.path.fileName.toString() }

                provider.notifyChildrenChanged()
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
        val treeUri = DocumentsContract.buildTreeDocumentUri(authority, ROOT_ID)
        provider.childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, ROOT_ID)
        val path = treeUri.createDocumentTreeRootPath()
        try {
            block(path)
        } finally {
            provider.releaseAll()
            path.fileSystem.close()
            provider.shutdown()
        }
    }

    private fun awaitLoadingSnapshotWaiting(provider: DirectoryProvider, snapshotIndex: Int = 0) {
        val scanned = when (snapshotIndex) {
            0 -> provider.loadingCursorScanned
            1 -> provider.secondLoadingCursorScanned
            else -> throw IllegalArgumentException("Unsupported loading snapshot index: $snapshotIndex")
        }
        assertTrue("The provider cursor should be fully scanned", scanned.await(5, TimeUnit.SECONDS))

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (true) {
            val worker = provider.listingWorker.get()
            if (worker?.state == Thread.State.WAITING) return
            if (worker?.state == Thread.State.TERMINATED || System.nanoTime() >= deadline) {
                assertEquals("The loader should be waiting for a provider notification", Thread.State.WAITING, worker?.state)
            }
            Thread.yield()
        }
    }

    private fun newExecutor(provider: DirectoryProvider): ExecutorService =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "document-filelist-test").also(provider.listingWorker::set)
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
        val isDirectory: Boolean = false,
        val lastModifiedMillis: Long? = 0
    )

    private class DirectoryProvider(private val initialEntries: List<Entry>) : ContentProvider() {
        private val allColumnQueryCountField = AtomicInteger()
        private val cursors = mutableListOf<TrackedCursor>()

        val allColumnSortOrders = mutableListOf<String?>()
        val observerRegistered = CountDownLatch(1)
        val loadingCursorClosed = CountDownLatch(1)
        val loadingCursorScanned = CountDownLatch(1)
        val secondLoadingCursorScanned = CountDownLatch(1)
        val secondAllColumnQuery = CountDownLatch(1)
        val blockEntered = CountDownLatch(1)
        private var blockRelease: CountDownLatch? = null
        private var blockAfterRows: Int? = null
        val directoryCheckEntered = CountDownLatch(1)
        private var directoryCheckRelease: CountDownLatch? = null
        private var blockedDirectoryId: String? = null
        private var loadingSnapshots: List<List<Entry>>? = null
        private var completedEntries: List<Entry>? = null
        private val childListQueryCounts = mutableMapOf<String, Int>()
        private val childListQueryCountsLock = Any()

        lateinit var childrenUri: Uri
        val listingWorker = AtomicReference<Thread?>()

        @Volatile
        var failAfterLoading = false

        val allColumnQueryCount: Int
            get() = allColumnQueryCountField.get()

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
            if (projection != null) {
                if (projection.contentEquals(CHILD_ID_NAME_COLUMNS)) {
                    if (documentId == blockedDirectoryId) {
                        directoryCheckEntered.countDown()
                        directoryCheckRelease!!.await()
                    }
                    synchronized(childListQueryCountsLock) {
                        childListQueryCounts[documentId] =
                            (childListQueryCounts[documentId] ?: 0) + 1
                    }
                }
                return trackedCursor(children, projection)
            }

            allColumnSortOrders += sortOrder
            listingWorker.compareAndSet(null, Thread.currentThread())
            if (shadowOf(context!!.contentResolver).getContentObservers(uri).isNotEmpty()) {
                observerRegistered.countDown()
            }
            val queryIndex = allColumnQueryCountField.getAndIncrement()
            if (queryIndex == 1) secondAllColumnQuery.countDown()
            if (queryIndex > 0 && failAfterLoading) {
                throw IllegalStateException("The completed directory query failed")
            }
            val snapshots = loadingSnapshots.orEmpty()
            if (queryIndex < snapshots.size) {
                val cursorClosedSignal = when (queryIndex) {
                    0 -> loadingCursorClosed
                    else -> null
                }
                val cursorScannedSignal = when (queryIndex) {
                    0 -> loadingCursorScanned
                    1 -> secondLoadingCursorScanned
                    else -> null
                }
                return trackedCursor(
                    snapshots[queryIndex], null, extraLoading = true,
                    cursorClosedSignal = cursorClosedSignal,
                    cursorScannedSignal = cursorScannedSignal
                )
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

        fun blockDirectoryChecks(documentId: String) {
            blockedDirectoryId = documentId
            directoryCheckRelease = CountDownLatch(1)
        }

        fun releaseDirectoryChecks() {
            directoryCheckRelease?.countDown()
        }

        fun setLoadingSnapshot(preview: List<Entry>, completed: List<Entry>?) {
            loadingSnapshots = listOf(preview)
            completedEntries = completed
        }

        fun setLoadingSnapshots(snapshots: List<List<Entry>>, completed: List<Entry>) {
            loadingSnapshots = snapshots
            completedEntries = completed
        }

        fun childListQueryCount(documentId: String): Int = synchronized(childListQueryCountsLock) {
            childListQueryCounts[documentId] ?: 0
        }

        fun releaseBlock() {
            blockRelease?.countDown()
        }

        fun notifyChildrenChanged() {
            RuntimeEnvironment.getApplication().contentResolver.notifyChange(childrenUri, null)
        }

        fun releaseAll() {
            releaseBlock()
            releaseDirectoryChecks()
            notifyChildrenChanged()
        }

        fun activeObserverCount(): Int =
            shadowOf(context!!.contentResolver).getContentObservers(childrenUri).size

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
            gateAfterRows: Int? = null,
            cursorClosedSignal: CountDownLatch? = null,
            cursorScannedSignal: CountDownLatch? = null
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
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED -> entry.lastModifiedMillis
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
                cursorClosedSignal,
                cursorScannedSignal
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
            val CHILD_ID_NAME_COLUMNS = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME
            )
        }
    }

    private class TrackedCursor(
        private val delegateCursor: Cursor,
        private val extraLoading: Boolean,
        private val gateEntered: CountDownLatch?,
        private val gateRelease: CountDownLatch?,
        private val gateAfterRows: Int?,
        private val cursorClosedSignal: CountDownLatch?,
        private val cursorScannedSignal: CountDownLatch?
    ) : CursorWrapper(delegateCursor) {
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
            else cursorScannedSignal?.countDown()
            return hasNext
        }

        override fun getExtras(): Bundle = if (extraLoading) {
            Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
        } else {
            super.getExtras()
        }

        override fun getNotificationUris(): MutableList<Uri>? = delegateCursor.notificationUris

        override fun close() {
            try {
                super.close()
            } finally {
                closed.countDown()
                cursorClosedSignal?.countDown()
            }
        }
    }

    private companion object {
        const val ROOT_ID = "sd-card"
    }
}
