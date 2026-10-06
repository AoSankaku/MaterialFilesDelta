/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.os.NetworkOnMainThreadException
import android.os.Parcel
import androidx.lifecycle.Observer
import androidx.recyclerview.widget.GridLayoutManager
import java8.nio.file.Path
import kotlinx.coroutines.runBlocking
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.cryptomator.CryptomatorFileSystemProvider
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider
import me.zhanghai.android.files.provider.webdav.WebDavFileSystemProvider
import me.zhanghai.android.files.provider.webdav.client.Protocol
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.FileSystemRoot
import me.zhanghai.android.files.util.use
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.URI
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class FileListRestorationTest {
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
    fun restoringOfflineRemotePaneDoesNotRequestMetadataAndKeepsItsSearchState(): Unit = runBlocking {
        val path = mock(Path::class.java)
        `when`(path.toRealPath()).thenThrow(NetworkOnMainThreadException())
        val saved = FileListSavedState(
            TrailData.of(path), true, "report", true, "reports", fileItemSetOf(), true, true
        )
        val viewModel = FileListViewModel()
        val observer = Observer<Path> { }
        viewModel.currentPathLiveData.observeForever(observer)
        try {
            viewModel.restoreState(saved)

            assertSame(path, viewModel.currentPath)
            assertTrue(viewModel.searchState.isSearching)
            assertEquals("report", viewModel.searchState.query)
            assertEquals("reports", viewModel.searchViewQuery)
            assertTrue(viewModel.isStorageAccessRequested)
            verify(path, never()).toRealPath()
            verify(path, never()).getFileSystem()
        } finally {
            viewModel.currentPathLiveData.removeObserver(observer)
        }
    }

    @Test
    fun parcelledNextcloudPaneRestoresWithoutConnectingAndReusesItsFileSystem() = runBlocking {
        val path = WebDavFileSystemProvider.getPath(
            URI.create("${Protocol.DAVS.scheme}://nextcloud-${UUID.randomUUID()}.example.test/remote.php/dav/files/user/Documents")
        )
        val fileSystem = path.fileSystem
        val saved = Parcel.obtain().use { parcel ->
            parcel.writeParcelable(state(path), 0)
            parcel.setDataPosition(0)
            checkNotNull(parcel.readParcelable<FileListSavedState>(javaClass.classLoader))
        }
        val viewModel = FileListViewModel()
        val observer = Observer<Path> { }
        viewModel.currentPathLiveData.observeForever(observer)
        try {
            viewModel.restoreState(saved)

            assertEquals(path, viewModel.currentPath)
            assertSame(fileSystem, viewModel.currentPath.fileSystem)
        } finally {
            viewModel.currentPathLiveData.removeObserver(observer)
            fileSystem.close()
        }
    }

    @Test
    fun restorationCannotReplaceANewerNavigation() = runBlocking {
        val newer = mock(Path::class.java)
        val old = mock(Path::class.java)
        val viewModel = FileListViewModel()
        val observer = Observer<Path> { }
        viewModel.currentPathLiveData.observeForever(observer)
        try {
            viewModel.resetTo(newer)
            viewModel.restoreState(state(old))

            assertSame(newer, viewModel.currentPath)
            assertFalse(viewModel.searchState.isSearching)
        } finally {
            viewModel.currentPathLiveData.removeObserver(observer)
        }
    }

    @Test
    fun restorationCannotReintroduceLockedVaultNamesOrSearchState() = runBlocking {
        val physical = LinuxFileSystemProvider.getPath(URI.create("file:///storage/emulated/0/vault"))
        val decrypted = CryptomatorFileSystemProvider.restorePath(
            physical, UUID.randomUUID().toString(), null
        ).resolve("private-folder")
        val saved = FileListSavedState(
            TrailData.of(decrypted), true, "private-query", true, "private-query",
            fileItemSetOf(), true, true
        )
        val viewModel = FileListViewModel()
        val observer = Observer<Path> { }
        viewModel.currentPathLiveData.observeForever(observer)
        try {
            viewModel.restoreState(saved)

            assertSame(physical, viewModel.currentPath)
            assertFalse(viewModel.searchState.isSearching)
            assertEquals("", viewModel.searchViewQuery)
            assertTrue(viewModel.selectedFiles.isEmpty())
        } finally {
            viewModel.currentPathLiveData.removeObserver(observer)
        }
    }

    @Test
    fun restoringAndScrollingDoesNotMutateCachedDirectoryOrRecentScrollState() = runBlocking {
        for (recentFiles in listOf(false, true)) {
            val path = mock(Path::class.java)
            val manager = GridLayoutManager(RuntimeEnvironment.getApplication(), 1)
            val original = checkNotNull(manager.onSaveInstanceState())
            val anchor = original.javaClass.getDeclaredField("mAnchorPosition")
                .apply { isAccessible = true }
            anchor.setInt(original, 4)
            val saved = FileListSavedState(
                TrailData.of(path).snapshot(original), false, "", false, "",
                fileItemSetOf(), false, false, recentFiles, if (recentFiles) original else null
            )
            val viewModel = FileListViewModel()
            viewModel.restoreState(saved)
            val restoredScroll = checkNotNull(viewModel.pendingState)
            assertNotSame(original, restoredScroll)

            manager.onRestoreInstanceState(restoredScroll)
            manager.scrollToPosition(9)

            assertEquals(-1, anchor.getInt(restoredScroll))
            assertEquals(4, anchor.getInt(original))
        }
    }

    private fun state(path: Path) = FileListSavedState(
        TrailData.of(path), false, "", false, "", fileItemSetOf(), false, false
    )
}
