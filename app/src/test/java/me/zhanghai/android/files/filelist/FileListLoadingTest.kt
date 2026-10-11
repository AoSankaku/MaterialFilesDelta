/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.os.Looper
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import java.net.URI
import java.text.Collator
import java8.nio.file.DirectoryStream
import java8.nio.file.FileSystem
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.spi.FileSystemProvider
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.cryptomator.RawVaultBrowseScope
import me.zhanghai.android.files.provider.common.FileChangeNotifications
import me.zhanghai.android.files.provider.common.PathObservable
import me.zhanghai.android.files.provider.common.PathObservableProvider
import me.zhanghai.android.files.provider.common.Searchable
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.FileSystemRoot
import me.zhanghai.android.files.util.Failure
import me.zhanghai.android.files.util.Loading
import me.zhanghai.android.files.util.Stateful
import me.zhanghai.android.files.util.Success
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Before
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito
import org.robolectric.Shadows.shadowOf
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.RuntimeEnvironment
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class FileListLoadingTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
            "me.zhanghai.android.files.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        )
        Settings.STORAGES.putValue(listOf(FileSystemRoot(null, true)))
        Settings.FILE_LIST_REFRESH_ON_PANE_SWITCH.putValue(false)
    }

    @Test
    fun successfulListIsReusedUntilManualRefresh() {
        val fixture = Fixture()
        val readCount = AtomicInteger()
        fixture.directoryAction = {
            readCount.incrementAndGet()
            emptyDirectoryStream()
        }
        val firstExecutor = QueuedExecutor()
        val first = FileListLiveData(fixture.path, null, firstExecutor)
        firstExecutor.runNext()
        idleMainLooper()
        assertTrue(first.value is Success)
        first.close()
        firstExecutor.shutdownNow()

        val secondExecutor = QueuedExecutor()
        val second = FileListLiveData(fixture.path, null, secondExecutor)
        try {
            assertTrue(second.value is Success)
            assertEquals(0, secondExecutor.submittedCount)
            assertEquals(1, readCount.get())

            second.loadValue()
            assertTrue(second.value is Loading)
            secondExecutor.runNext()
            idleMainLooper()

            assertTrue(second.value is Success)
            assertEquals(2, readCount.get())
        } finally {
            second.close()
            secondExecutor.shutdownNow()
        }
    }

    @Test
    fun refreshSettingAlwaysLoadsANewSnapshot() {
        val fixture = Fixture()
        val readCount = AtomicInteger()
        fixture.directoryAction = {
            readCount.incrementAndGet()
            emptyDirectoryStream()
        }
        val firstExecutor = QueuedExecutor()
        val first = FileListLiveData(fixture.path, null, firstExecutor)
        try {
            firstExecutor.runNext()
            idleMainLooper()
            assertTrue(first.value is Success)
        } finally {
            first.close()
            firstExecutor.shutdownNow()
        }

        Settings.FILE_LIST_REFRESH_ON_PANE_SWITCH.putValue(true)
        val secondExecutor = QueuedExecutor()
        val second = FileListLiveData(fixture.path, null, secondExecutor)
        try {
            assertTrue(second.value is Loading)
            assertEquals(1, secondExecutor.submittedCount)
            secondExecutor.runNext()
            idleMainLooper()

            assertTrue(second.value is Success)
            assertEquals(2, readCount.get())
        } finally {
            second.close()
            secondExecutor.shutdownNow()
            Settings.FILE_LIST_REFRESH_ON_PANE_SWITCH.putValue(false)
        }
    }

    @Test
    fun removingCurrentDirectoryImmediatelyFailsAndRejectsStaleRead() {
        val fixture = Fixture()
        val executor = QueuedExecutor()
        val liveData = FileListLiveData(fixture.path, null, executor)
        val staleRevision = FileListCache.revision(fixture.path)
        try {
            FileListCache.remove(fixture.path)

            val failure = liveData.value as Failure<List<FileItem>>
            assertTrue(failure.value!!.isEmpty())
            assertTrue(failure.throwable is java8.nio.file.NoSuchFileException)
            assertFalse(FileListCache.put(fixture.path, emptyList(), staleRevision))

            executor.runNext()
            idleMainLooper()
            assertSame(failure, liveData.value)
        } finally {
            liveData.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun appChangeBurstCoalescesReloadAndRejectsStaleCompletion() {
        val fixture = Fixture()
        val readCount = AtomicInteger()
        fixture.directoryAction = {
            when (readCount.incrementAndGet()) {
                2 -> object : DirectoryStream<Path> {
                    override fun iterator(): MutableIterator<Path> =
                        mutableListOf(fixture.childPath).iterator()
                    override fun close() = Unit
                }
                else -> emptyDirectoryStream()
            }
        }
        val executor = QueuedExecutor()
        val liveData = FileListLiveData(fixture.path, null, executor)
        try {
            executor.runNext()
            idleMainLooper()
            assertTrue(liveData.value is Success)

            repeat(3) { FileChangeNotifications.changed(fixture.path) }
            idleMainLooper()
            assertEquals(2, executor.submittedCount)
            assertTrue(liveData.value is Loading)

            FileChangeNotifications.changed(fixture.path)
            idleMainLooper()
            executor.runNext()
            idleMainLooper()
            assertEquals(3, executor.submittedCount)
            assertTrue(liveData.value is Loading)

            executor.runNext()
            idleMainLooper()
            val result = liveData.value as Success<List<FileItem>>
            assertTrue(result.value.isEmpty())
            assertEquals(3, readCount.get())
        } finally {
            liveData.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun nonCacheableReadReloadsOnceWhenChangedWhileLoading() {
        val fixture = Fixture()
        val executor = QueuedExecutor()
        val rawVaultScope = Mockito.mock(RawVaultBrowseScope::class.java)
        val liveData = FileListLiveData(fixture.path, rawVaultScope, executor)
        try {
            FileChangeNotifications.changed(fixture.path)
            idleMainLooper()

            executor.runNext()
            idleMainLooper()
            assertTrue(liveData.value is Loading)
            assertEquals(2, executor.submittedCount)

            executor.runNext()
            idleMainLooper()
            assertTrue(liveData.value is Success)
            assertEquals(2, executor.submittedCount)
        } finally {
            liveData.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun pathObserverFollowsRefreshSettingChanges() {
        val fixture = Fixture()
        val observable = RecordingPathObservable()
        val observationCount = AtomicInteger()
        fixture.observationAction = {
            observationCount.incrementAndGet()
            observable
        }
        val executor = QueuedExecutor()
        val liveData = FileListLiveData(fixture.path, null, executor)
        try {
            assertFalse(observable.registered.await(200, TimeUnit.MILLISECONDS))
            assertEquals(0, observationCount.get())

            Settings.FILE_LIST_REFRESH_ON_PANE_SWITCH.putValue(true)
            assertTrue(observable.registered.await(5, TimeUnit.SECONDS))
            assertEquals(1, observationCount.get())

            Settings.FILE_LIST_REFRESH_ON_PANE_SWITCH.putValue(false)
            assertTrue(observable.closed.await(5, TimeUnit.SECONDS))
        } finally {
            liveData.close()
            executor.shutdownNow()
            Settings.FILE_LIST_REFRESH_ON_PANE_SWITCH.putValue(false)
        }
    }

    @Test
    fun sharedDirectoryContentsSurviveLoaderRecreationUntilRefresh(): Unit = runBlocking {
        val fileSystem = DirectoryContentsTestFileSystem()
        val path = fileSystem.directory("totals-cache")
        fileSystem.setChildren(path, fileSystem.file("child", 17))
        val changes = Channel<Path>(Channel.UNLIMITED)
        val first = DirectoryContentsLoader(this, useSharedCache = true) {
            changes.trySend(it)
        }
        try {
            first.load(path)
            assertEquals(path, withTimeout(5_000) { changes.receive() })
            assertEquals(DirectoryContents(1, 17), (first.load(path) as Success).value)
            assertEquals(1, fileSystem.openedDirectories.size)
            first.clear()

            val second = DirectoryContentsLoader(this, useSharedCache = true) {
                changes.trySend(it)
            }
            try {
                assertEquals(DirectoryContents(1, 17), (second.load(path) as Success).value)
                assertTrue(changes.tryReceive().isFailure)
                assertEquals(1, fileSystem.openedDirectories.size)

                FileListCache.refresh(path)
                second.clear()
                second.load(path)
                assertEquals(path, withTimeout(5_000) { changes.receive() })
                assertEquals(2, fileSystem.openedDirectories.size)
            } finally {
                second.clear()
            }
        } finally {
            first.clear()
            changes.close()
        }
    }

    @Test
    fun removalsFilterParentAndInvalidateDescendantsAndAncestorTotals() {
        val base = LinuxFileSystemProvider.getPath(
            URI.create("file:///cache-test-${java.util.UUID.randomUUID()}")
        )
        val parent = base.resolve("parent")
        val child = parent.resolve("child")
        val descendant = child.resolve("descendant")
        val removedChild = fileItem(child)
        val descendantItem = fileItem(descendant)
        assertTrue(FileListCache.put(parent, listOf(removedChild), FileListCache.revision(parent)))
        assertTrue(FileListCache.put(child, listOf(descendantItem), FileListCache.revision(child)))
        assertTrue(FileListCache.put(descendant, emptyList(), FileListCache.revision(descendant)))
        val rootContentsRevision = FileListCache.directoryContentsRevision(base)
        assertTrue(
            FileListCache.putDirectoryContents(
                base, DirectoryContents(2, 20), rootContentsRevision
            )
        )

        FileListCache.remove(child)

        assertEquals(emptyList<FileItem>(), FileListCache.get(parent))
        assertNull(FileListCache.get(child))
        assertNull(FileListCache.get(descendant))
        assertFalse(
            FileListCache.putDirectoryContents(
                base, DirectoryContents(2, 20), rootContentsRevision
            )
        )

        val currentContentsRevision = FileListCache.directoryContentsRevision(base)
        assertTrue(FileListCache.put(child, listOf(descendantItem), FileListCache.revision(child)))
        FileListCache.remove(parent)
        assertNull(FileListCache.get(child))
        assertNull(FileListCache.get(descendant))
        assertFalse(
            FileListCache.putDirectoryContents(
                base, DirectoryContents(2, 20), currentContentsRevision
            )
        )
    }

    @Test
    fun disablingSharedDirectoryContentsCacheClearsLocalSnapshot(): Unit = runBlocking {
        val fileSystem = DirectoryContentsTestFileSystem()
        val path = fileSystem.directory("shared-cache-disable")
        fileSystem.setChildren(path, fileSystem.file("child", 17))
        assertTrue(
            FileListCache.putDirectoryContents(
                path, DirectoryContents(9, 90), FileListCache.directoryContentsRevision(path)
            )
        )
        val changes = Channel<Path>(Channel.UNLIMITED)
        val loader = DirectoryContentsLoader(this, useSharedCache = true) {
            changes.trySend(it)
        }
        try {
            assertEquals(DirectoryContents(9, 90), (loader.load(path) as Success).value)
            assertTrue(fileSystem.openedDirectories.isEmpty())

            loader.setSharedCacheEnabled(false)
            assertTrue(loader.load(path) is Loading)
            assertEquals(path, withTimeout(5_000) { changes.receive() })
            assertEquals(DirectoryContents(1, 17), (loader.load(path) as Success).value)
            assertEquals(listOf(path), fileSystem.openedDirectories)
        } finally {
            loader.clear()
            changes.close()
        }
    }

    @Test
    fun reloadInvalidatesQueuedNormalFailure() {
        val fixture = Fixture()
        val executor = QueuedExecutor()
        val oldFailure = IOException("Old request failed")
        var request = 0
        fixture.directoryAction = {
            if (++request == 1) throw oldFailure
            emptyDirectoryStream()
        }
        val liveData = FileListLiveData(fixture.path, null, executor)
        try {
            executor.runNext()
            liveData.loadValue()
            val currentLoading = liveData.value
            assertTrue(currentLoading is Loading)
            idleMainLooper()
            assertSame(currentLoading, liveData.value)
            executor.runNext()
            idleMainLooper()

            assertTrue(liveData.value is Success)
        } finally {
            liveData.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun reloadInvalidatesQueuedNormalSuccessAndShowsCurrentFailure() {
        val fixture = Fixture()
        val executor = QueuedExecutor()
        val currentFailure = IOException("Current request failed")
        var request = 0
        fixture.directoryAction = {
            if (++request == 1) emptyDirectoryStream() else throw currentFailure
        }
        val liveData = FileListLiveData(fixture.path, null, executor)
        try {
            executor.runNext()
            liveData.loadValue()
            val currentLoading = liveData.value
            assertTrue(currentLoading is Loading)
            idleMainLooper()
            assertSame(currentLoading, liveData.value)
            executor.runNext()
            idleMainLooper()

            val failure = liveData.value as Failure<List<FileItem>>
            assertSame(currentFailure, failure.throwable)
        } finally {
            liveData.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun runningCancelledFailureCannotReplaceCurrentResult() {
        val fixture = Fixture()
        val executor = QueuedExecutor()
        val oldStarted = CountDownLatch(1)
        val oldInterrupted = CountDownLatch(1)
        val releaseOld = CountDownLatch(1)
        val requestCount = AtomicInteger()
        val oldFailure = IOException("Old request failed after cancellation")
        fixture.directoryAction = {
            if (requestCount.incrementAndGet() == 1) {
                awaitReleaseIgnoringInterrupt(oldStarted, oldInterrupted, releaseOld)
                throw oldFailure
            }
            emptyDirectoryStream()
        }
        val liveData = FileListLiveData(fixture.path, null, executor)
        var oldThread: Thread? = null
        try {
            oldThread = executor.startNext()
            assertTrue(oldStarted.await(5, TimeUnit.SECONDS))
            liveData.loadValue()
            assertTrue(oldInterrupted.await(5, TimeUnit.SECONDS))

            executor.runNext()
            idleMainLooper()
            val currentResult = liveData.value
            assertTrue(currentResult is Success)

            releaseOld.countDown()
            oldThread.join(5000)
            assertFalse(oldThread.isAlive)
            idleMainLooper()
            assertSame(currentResult, liveData.value)
        } finally {
            releaseOld.countDown()
            liveData.close()
            oldThread?.join(5000)
            executor.shutdownNow()
        }
    }

    @Test
    fun closeInvalidatesQueuedNormalResultAndLaterLoads() {
        val fixture = Fixture()
        val executor = QueuedExecutor()
        val liveData = FileListLiveData(fixture.path, null, executor)
        executor.runNext()
        val submissionsBeforeClose = executor.submittedCount
        liveData.close()
        liveData.loadValue()
        idleMainLooper()

        assertTrue(liveData.value is Loading)
        assertEquals(submissionsBeforeClose, executor.submittedCount)
        executor.shutdownNow()
    }

    @Test
    fun closePreventsQueuedPathChangeFromStartingAnotherLoad() {
        val fixture = Fixture()
        val observable = RecordingPathObservable()
        fixture.observationAction = { observable }
        val executor = QueuedExecutor()
        Settings.FILE_LIST_REFRESH_ON_PANE_SWITCH.putValue(true)
        val liveData = FileListLiveData(fixture.path, null, executor)
        val observer = Observer<Stateful<List<FileItem>>> {}
        try {
            liveData.observeForever(observer)
            assertTrue(observable.registered.await(5, TimeUnit.SECONDS))
            val submissionsBeforeClose = executor.submittedCount
            liveData.close()
            observable.notifyObservers()
            idleMainLooper()

            assertEquals(submissionsBeforeClose, executor.submittedCount)
        } finally {
            liveData.removeObserver(observer)
            liveData.close()
            executor.shutdownNow()
            Settings.FILE_LIST_REFRESH_ON_PANE_SWITCH.putValue(false)
        }
    }

    @Test
    fun searchReloadInvalidatesQueuedProgressAndResult() {
        val fixture = Fixture()
        val executor = QueuedExecutor()
        var request = 0
        fixture.searchAction = { onPaths ->
            if (++request == 1) onPaths(emptyList())
        }
        val liveData = SearchFileListLiveData(fixture.path, "query", null, executor)
        try {
            executor.runNext()
            liveData.loadValue()
            val currentLoading = liveData.value
            idleMainLooper()
            assertSame(currentLoading, liveData.value)
            executor.runNext()
            idleMainLooper()

            assertTrue(liveData.value is Success)
        } finally {
            liveData.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun runningCancelledSearchProgressCannotReplaceCurrentResult() {
        val fixture = Fixture()
        val executor = QueuedExecutor()
        val oldStarted = CountDownLatch(1)
        val oldInterrupted = CountDownLatch(1)
        val releaseOld = CountDownLatch(1)
        val requestCount = AtomicInteger()
        fixture.searchAction = { onPaths ->
            if (requestCount.incrementAndGet() == 1) {
                onPaths(listOf(fixture.childPath))
                awaitReleaseIgnoringInterrupt(oldStarted, oldInterrupted, releaseOld)
            }
        }
        val liveData = SearchFileListLiveData(fixture.path, "query", null, executor)
        var oldThread: Thread? = null
        try {
            oldThread = executor.startNext()
            assertTrue(oldStarted.await(5, TimeUnit.SECONDS))
            liveData.loadValue()
            val currentLoading = liveData.value
            assertTrue(currentLoading is Loading)
            assertTrue(oldInterrupted.await(5, TimeUnit.SECONDS))
            idleMainLooper()
            assertSame(currentLoading, liveData.value)
            assertTrue(liveData.value!!.value!!.isEmpty())

            executor.runNext()
            idleMainLooper()
            val currentResult = liveData.value
            assertTrue(currentResult is Success)
            assertTrue(currentResult!!.value!!.isEmpty())

            releaseOld.countDown()
            oldThread.join(5000)
            assertFalse(oldThread.isAlive)
            idleMainLooper()
            assertSame(currentResult, liveData.value)
        } finally {
            releaseOld.countDown()
            liveData.close()
            oldThread?.join(5000)
            executor.shutdownNow()
        }
    }

    @Test
    fun searchFailureRetainsFilesFoundByThatRequest() {
        val fixture = Fixture()
        val executor = QueuedExecutor()
        val failure = IOException("Search failed")
        fixture.searchAction = { onPaths ->
            onPaths(listOf(fixture.childPath))
            throw failure
        }
        val liveData = SearchFileListLiveData(fixture.path, "query", null, executor)
        try {
            executor.runNext()
            idleMainLooper()

            val state = liveData.value as Failure<List<FileItem>>
            assertSame(failure, state.throwable)
            assertEquals(listOf(fixture.childPath), state.value?.map { it.path })
        } finally {
            liveData.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun manualReloadIsIgnoredWhileInitialListIsLoading() {
        val viewModel = FileListViewModel()
        val field = FileListViewModel::class.java.getDeclaredField("_fileListLiveData")
            .apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val fileList = field.get(viewModel) as MutableLiveData<Stateful<List<FileItem>>>
        val loading = Loading(emptyList<FileItem>())
        fileList.value = loading

        viewModel.reload()

        assertSame(loading, fileList.value)
    }

    private fun fileItem(path: Path): FileItem = FileItem(
        path,
        Collator.getInstance().getCollationKey(path.fileName.toString()),
        Mockito.mock(BasicFileAttributes::class.java),
        null,
        null,
        false,
        MimeType.ANY
    )

    private class Fixture {
        val path: Path = Mockito.mock(Path::class.java)
        val childPath: Path = Mockito.mock(Path::class.java)
        private val fileSystem = Mockito.mock(FileSystem::class.java)
        private val provider = Mockito.mock(
            FileSystemProvider::class.java,
            Mockito.withSettings().extraInterfaces(PathObservableProvider::class.java, Searchable::class.java)
        )
        private val observableProvider = provider as PathObservableProvider
        private val searchable = provider as Searchable
        private val childAttributes = Mockito.mock(BasicFileAttributes::class.java)

        var directoryAction: () -> DirectoryStream<Path> = { emptyDirectoryStream() }
        var observationAction: () -> PathObservable = {
            throw UnsupportedOperationException("Path observation is unavailable in this test")
        }
        var searchAction: ((List<Path>) -> Unit) -> Unit = {}

        init {
            Mockito.`when`(path.fileSystem).thenReturn(fileSystem)
            Mockito.`when`(fileSystem.provider()).thenReturn(provider)
            Mockito.`when`(path.toString()).thenReturn("/remote")
            Mockito.doThrow(UnsupportedOperationException("No real path"))
                .`when`(path).toRealPath()
            Mockito.doAnswer { directoryAction() }
                .`when`(provider).newDirectoryStream(eq(path), any())
            Mockito.doAnswer { invocation ->
                val requestedPath = invocation.getArgument<Path>(0)
                if (requestedPath == childPath) childAttributes
                else throw IOException("No vault markers")
            }.`when`(provider).readAttributes(
                any(Path::class.java), eq(BasicFileAttributes::class.java), any()
            )
            Mockito.doAnswer { observationAction() }.`when`(observableProvider)
                .observe(eq(path) ?: path, anyLong())
            Mockito.doAnswer { invocation ->
                val onPaths = invocation.getArgument<(List<Path>) -> Unit>(3)
                searchAction(onPaths)
                null
            }.`when`(searchable).search(
                eq(path) ?: path, anyString(), anyLong(), any<(List<Path>) -> Unit>() ?: {}
            )

            Mockito.`when`(childPath.fileSystem).thenReturn(fileSystem)
            Mockito.`when`(childPath.fileName).thenReturn(childPath)
            Mockito.`when`(childPath.toString()).thenReturn("partial.txt")
            Mockito.`when`(childAttributes.isSymbolicLink).thenReturn(false)
            Mockito.`when`(childAttributes.isDirectory).thenReturn(false)
        }
    }

    private class RecordingPathObservable : PathObservable {
        val registered = CountDownLatch(1)
        val closed = CountDownLatch(1)
        private var observer: (() -> Unit)? = null

        override fun addObserver(observer: () -> Unit) {
            this.observer = observer
            registered.countDown()
        }

        override fun removeObserver(observer: () -> Unit) = Unit

        override fun close() {
            closed.countDown()
        }

        fun notifyObservers() {
            observer?.invoke()
        }
    }

    private class QueuedExecutor : AbstractExecutorService() {
        private val commands = ArrayDeque<Runnable>()
        private var stopped = false
        var submittedCount = 0
            private set

        override fun execute(command: Runnable) {
            check(!stopped)
            ++submittedCount
            commands.addLast(command)
        }

        fun runNext() {
            check(commands.isNotEmpty())
            commands.removeFirst().run()
        }

        fun startNext(): Thread {
            check(commands.isNotEmpty())
            return Thread(commands.removeFirst()).apply { start() }
        }

        override fun shutdown() {
            stopped = true
        }

        override fun shutdownNow(): MutableList<Runnable> {
            stopped = true
            return mutableListOf<Runnable>().also { result ->
                while (commands.isNotEmpty()) result += commands.removeFirst()
            }
        }

        override fun isShutdown() = stopped

        override fun isTerminated() = stopped && commands.isEmpty()

        override fun awaitTermination(timeout: Long, unit: TimeUnit) = isTerminated
    }

    private companion object {
        fun awaitReleaseIgnoringInterrupt(
            started: CountDownLatch,
            interrupted: CountDownLatch,
            release: CountDownLatch
        ) {
            started.countDown()
            try {
                check(release.await(5, TimeUnit.SECONDS)) { "Timed out waiting for test release" }
            } catch (_: InterruptedException) {
                interrupted.countDown()
                check(release.await(5, TimeUnit.SECONDS)) { "Timed out waiting for test release" }
            }
        }

        fun emptyDirectoryStream(): DirectoryStream<Path> = object : DirectoryStream<Path> {
            override fun iterator(): MutableIterator<Path> = mutableListOf<Path>().iterator()
            override fun close() = Unit
        }

        fun idleMainLooper() {
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
