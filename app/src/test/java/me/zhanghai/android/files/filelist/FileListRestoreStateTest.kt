/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.os.NetworkOnMainThreadException
import android.os.Parcel
import androidx.lifecycle.Observer
import java.net.URI
import java.text.Collator
import java8.nio.file.DirectoryStream
import java8.nio.file.FileSystem
import java8.nio.file.LinkOption
import java8.nio.file.NoSuchFileException
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.spi.FileSystemProvider
import kotlinx.coroutines.runBlocking
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.provider.common.PathObservableProvider
import me.zhanghai.android.files.provider.webdav.WebDavFileSystemProvider
import me.zhanghai.android.files.provider.webdav.client.Protocol
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.FileSystemRoot
import me.zhanghai.android.files.util.Failure
import me.zhanghai.android.files.util.Success
import me.zhanghai.android.files.util.readParcelable
import me.zhanghai.android.files.util.use
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.withSettings
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class FileListRestoreStateTest {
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
    }

    @Test
    fun restoringRemotePaneDoesNotReadMetadataOnMainAndPreservesState() {
        val remote = RemoteFixture()
        val root = remote.newPath("/nextcloud", null)
        val currentPath = remote.newPath("/nextcloud/Documents", root)
        val parentScroll = scrollState("parent")
        val childScroll = scrollState("child")
        val selected = fileItem(currentPath)
        stubReadAttributes(remote) { throw NetworkOnMainThreadException() }
        val state = FileListSavedState(
            trailData = TrailData.of(currentPath)
                .navigateTo(childScroll, root)
                .snapshot(parentScroll),
            isSearching = true,
            searchQuery = "report",
            isSearchViewExpanded = true,
            searchViewQuery = "reports",
            selectedFiles = fileItemSetOf(selected),
            isStorageAccessRequested = true,
            isNotificationPermissionRequested = true
        )
        val viewModel = FileListViewModel()
        observeCurrentPath(viewModel)

        runBlocking { viewModel.restoreState(state) }

        assertSame(root, viewModel.currentPath)
        assertTrue(viewModel.searchState.isSearching)
        assertEquals("report", viewModel.searchState.query)
        assertTrue(viewModel.isSearchViewExpanded)
        assertEquals("reports", viewModel.searchViewQuery)
        assertSame(selected, viewModel.selectedFiles.single())
        assertTrue(viewModel.isStorageAccessRequested)
        assertTrue(viewModel.isNotificationPermissionRequested)
        assertScrollState("parent", viewModel.pendingState)
        viewModel.navigateTo(parentScroll, currentPath)
        assertSame(currentPath, viewModel.currentPath)
        assertScrollState("child", viewModel.pendingState)
        Mockito.verify(remote.provider, Mockito.never()).readAttributes(
            any(Path::class.java) ?: currentPath,
            eq(BasicFileAttributes::class.java),
            any(LinkOption::class.java) ?: LinkOption.NOFOLLOW_LINKS
        )
    }

    @Test
    fun parcelledNextcloudWebDavPaneReusesItsFileSystemOnRestore() {
        val host = "nextcloud-restore-${System.nanoTime()}.example.test"
        val path = WebDavFileSystemProvider.getPath(
            URI.create("${Protocol.DAVS.scheme}://$host/remote.php/dav/files/alice/Documents")
        )
        val fileSystem = path.fileSystem
        try {
            val state = FileListSavedState(
                TrailData.of(path), false, "", false, "", fileItemSetOf(), false, false
            )
            val restoredState = parcelRoundTrip(state)
            val viewModel = FileListViewModel()
            observeCurrentPath(viewModel)

            runBlocking { viewModel.restoreState(restoredState) }

            assertEquals(path.toString(), viewModel.currentPath.toString())
            assertSame(fileSystem, viewModel.currentPath.fileSystem)
            assertSame(WebDavFileSystemProvider, viewModel.currentPath.fileSystem.provider())
        } finally {
            fileSystem.close()
        }
    }

    @Test
    fun backgroundLoadRoutesCiphertextDescendantToVaultLauncher() {
        val remote = RemoteFixture()
        val root = remote.newPath("/cloud/vault", null)
        val descendant = remote.newPath("/cloud/vault/ciphertext", root)
        val rootConfig = remote.newPath("/cloud/vault/vault.cryptomator", null)
        val descendantConfig = remote.newPath("/cloud/vault/ciphertext/vault.cryptomator", null)
        val descendantMasterkey = remote.newPath(
            "/cloud/vault/ciphertext/masterkey.cryptomator", null
        )
        val rootFileName = remote.newPath("vault", null)
        val rootAttributes = attributes(isDirectory = true)
        val descendantAttributes = attributes(isDirectory = true)
        val configAttributes = attributes(isRegularFile = true)
        Mockito.`when`(root.resolve("vault.cryptomator")).thenReturn(rootConfig)
        Mockito.`when`(descendant.resolve("vault.cryptomator")).thenReturn(descendantConfig)
        Mockito.`when`(descendant.resolve("masterkey.cryptomator")).thenReturn(descendantMasterkey)
        Mockito.`when`(root.fileName).thenReturn(rootFileName)
        stubReadAttributes(remote) { path ->
            when (path) {
                root -> rootAttributes
                descendant -> descendantAttributes
                rootConfig -> configAttributes
                else -> throw NoSuchFileException(path.toString())
            }
        }
        val restoredViewModel = FileListViewModel()
        observeCurrentPath(restoredViewModel)
        runBlocking {
            restoredViewModel.restoreState(
                FileListSavedState(
                    TrailData.of(descendant), false, "", false, "", fileItemSetOf(), false, false
                )
            )
        }
        assertSame(descendant, restoredViewModel.currentPath)
        val executor = QueuedExecutor()
        val liveData = FileListLiveData(descendant, null, executor)
        try {
            executor.runNextOnWorker()
            idleMainLooper()

            val state = liveData.value as Success<List<FileItem>>
            assertEquals(1, state.value.size)
            assertSame(root, state.value.single().path)
            assertTrue(state.value.single().isVaultLauncher)
            Mockito.verify(remote.provider, Mockito.never()).newDirectoryStream(
                eq(descendant) ?: descendant,
                any<DirectoryStream.Filter<Path>>() ?: DirectoryStream.Filter { true }
            )
        } finally {
            liveData.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun offlineRemotePaneRestoresAndReportsFailureFromBackgroundLoad() {
        val remote = RemoteFixture()
        val offline = IOException("Nextcloud is offline")
        stubReadAttributes(remote) { throw offline }
        doThrow(offline).`when`(remote.provider).newDirectoryStream(
            eq(remote.path) ?: remote.path,
            any<DirectoryStream.Filter<Path>>() ?: DirectoryStream.Filter { true }
        )
        val viewModel = FileListViewModel()
        observeCurrentPath(viewModel)
        val state = FileListSavedState(
            TrailData.of(remote.path), false, "", false, "", fileItemSetOf(), false, false
        )

        runBlocking { viewModel.restoreState(state) }
        assertSame(remote.path, viewModel.currentPath)
        Mockito.verify(remote.provider, Mockito.never()).readAttributes(
            any(Path::class.java) ?: remote.path,
            eq(BasicFileAttributes::class.java),
            any(LinkOption::class.java) ?: LinkOption.NOFOLLOW_LINKS
        )

        val executor = QueuedExecutor()
        val liveData = FileListLiveData(remote.path, null, executor)
        try {
            executor.runNextOnWorker()
            idleMainLooper()

            val failure = liveData.value as Failure<List<FileItem>>
            assertSame(offline, failure.throwable)
            assertFalse(Looper.getMainLooper().thread === executor.lastWorker)
        } finally {
            liveData.close()
            executor.shutdownNow()
        }
    }

    private class RemoteFixture {
        val fileSystem = mock(FileSystem::class.java)
        val provider = mock(
            FileSystemProvider::class.java,
            withSettings().extraInterfaces(PathObservableProvider::class.java)
        )
        private val observableProvider = provider as PathObservableProvider
        val path: Path = newPath("/nextcloud/Documents", null)

        init {
            Mockito.`when`(fileSystem.provider()).thenReturn(provider)
            doAnswer { throw UnsupportedOperationException("No path observation in test") }
                .`when`(observableProvider).observe(eq(path) ?: path, anyLong())
        }

        fun newPath(value: String, parent: Path?): Path = mock(Path::class.java).also { path ->
            Mockito.`when`(path.fileSystem).thenReturn(fileSystem)
            Mockito.`when`(path.parent).thenReturn(parent)
            Mockito.`when`(path.toString()).thenReturn(value)
            Mockito.`when`(path.toRealPath()).thenReturn(path)
        }
    }

    private class QueuedExecutor : AbstractExecutorService() {
        private val commands = ArrayDeque<Runnable>()
        private var stopped = false
        var lastWorker: Thread? = null
            private set

        override fun execute(command: Runnable) {
            check(!stopped)
            commands.addLast(command)
        }

        fun runNextOnWorker() {
            val worker = Thread(commands.removeFirst(), "file-list-test-worker")
            lastWorker = worker
            worker.start()
            worker.join(5_000)
            check(!worker.isAlive) { "Timed out waiting for file-list worker" }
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
        fun stubReadAttributes(remote: RemoteFixture, action: (Path) -> BasicFileAttributes) {
            doAnswer { invocation -> action(invocation.getArgument(0)) }.`when`(remote.provider)
                .readAttributes(
                    any(Path::class.java) ?: remote.path,
                    eq(BasicFileAttributes::class.java),
                    any(LinkOption::class.java) ?: LinkOption.NOFOLLOW_LINKS
                )
        }

        fun attributes(isDirectory: Boolean = false, isRegularFile: Boolean = false) =
            mock(BasicFileAttributes::class.java).also {
                Mockito.`when`(it.isSymbolicLink).thenReturn(false)
                Mockito.`when`(it.isDirectory).thenReturn(isDirectory)
                Mockito.`when`(it.isRegularFile).thenReturn(isRegularFile)
            }

        fun fileItem(path: Path) = FileItem(
            path, Collator.getInstance().getCollationKey("selected"),
            mock(BasicFileAttributes::class.java), null, null, false, MimeType.GENERIC
        )

        fun scrollState(value: String) = Bundle().apply { putString("scroll-state", value) }

        fun assertScrollState(expected: String, state: android.os.Parcelable?) {
            assertEquals(expected, (state as Bundle).getString("scroll-state"))
        }

        inline fun <reified T : android.os.Parcelable> parcelRoundTrip(value: T): T {
            val bytes = Parcel.obtain().use { parcel ->
                parcel.writeParcelable(value, 0)
                parcel.marshall()
            }
            return Parcel.obtain().use { parcel ->
                parcel.unmarshall(bytes, 0, bytes.size)
                parcel.setDataPosition(0)
                parcel.readParcelable<T>()!!
            }
        }

        fun idleMainLooper() {
            shadowOf(Looper.getMainLooper()).idle()
        }

        fun observeCurrentPath(viewModel: FileListViewModel) {
            viewModel.currentPathLiveData.observeForever(Observer {})
        }
    }
}
