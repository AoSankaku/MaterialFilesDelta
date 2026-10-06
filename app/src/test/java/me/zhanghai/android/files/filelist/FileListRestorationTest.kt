/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.os.Looper
import androidx.recyclerview.widget.GridLayoutManager
import java8.nio.file.FileSystem
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.spi.FileSystemProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.cryptomator.CryptomatorFileSystemProvider
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.FileSystemRoot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.URI
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
    fun slowVaultDetectionDoesNotBlockNavigationOrReplaceANewerTrail() {
        val fixture = BlockingPath()
        val viewModel = FileListViewModel()
        val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)
        val observer = androidx.lifecycle.Observer<Path> { }
        viewModel.currentPathLiveData.observeForever(observer)
        try {
            val restoration = scope.launch { viewModel.restoreState(state(fixture.path)) }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(fixture.started.await(5, TimeUnit.SECONDS))
            assertFalse(viewModel.hasTrail)

            val newerPath = mock(Path::class.java)
            viewModel.resetTo(newerPath)
            assertSame(newerPath, viewModel.currentPath)
            fixture.release.countDown()
            drainUntil { restoration.isCompleted }

            assertSame(newerPath, viewModel.currentPath)
            assertFalse(restoration.isCancelled)
        } finally {
            fixture.release.countDown()
            scope.cancel()
            viewModel.currentPathLiveData.removeObserver(observer)
        }
    }

    @Test
    fun destroyedViewInterruptsValidationAndCannotRestoreItsTrail() {
        val fixture = BlockingPath()
        val viewModel = FileListViewModel()
        val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)
        try {
            val restoration = scope.launch { viewModel.restoreState(state(fixture.path)) }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(fixture.started.await(5, TimeUnit.SECONDS))

            scope.cancel()
            assertTrue(fixture.interrupted.await(5, TimeUnit.SECONDS))
            drainUntil { restoration.isCompleted }

            assertTrue(restoration.isCancelled)
            assertFalse(viewModel.hasTrail)
        } finally {
            fixture.release.countDown()
            scope.cancel()
        }
    }

    @Test
    fun restorationCannotReintroduceLockedVaultNamesOrSearchState() {
        val physical = LinuxFileSystemProvider.getPath(URI.create("file:///storage/emulated/0/vault"))
        val decrypted = CryptomatorFileSystemProvider.restorePath(
            physical, UUID.randomUUID().toString(), null
        ).resolve("private-folder")
        val saved = FileListSavedState(
            TrailData.of(decrypted), true, "private-query", true, "private-query",
            fileItemSetOf(), true, true
        )
        val viewModel = FileListViewModel()
        val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)
        val observer = androidx.lifecycle.Observer<Path> { }
        viewModel.currentPathLiveData.observeForever(observer)
        try {
            val restoration = scope.launch { viewModel.restoreState(saved) }
            drainUntil { restoration.isCompleted }

            assertSame(physical, viewModel.currentPath)
            assertFalse(viewModel.searchState.isSearching)
            assertEquals("", viewModel.searchViewQuery)
            assertTrue(viewModel.selectedFiles.isEmpty())
        } finally {
            scope.cancel()
            viewModel.currentPathLiveData.removeObserver(observer)
        }
    }

    @Test
    fun restoringAndScrollingDoesNotMutateCachedDirectoryOrRecentScrollState() {
        for (recentFiles in listOf(false, true)) {
            val fixture = BlockingPath().apply { release.countDown() }
            val manager = GridLayoutManager(RuntimeEnvironment.getApplication(), 1)
            val original = checkNotNull(manager.onSaveInstanceState())
            val anchor = original.javaClass.getDeclaredField("mAnchorPosition")
                .apply { isAccessible = true }
            anchor.setInt(original, 4)
            val saved = FileListSavedState(
                TrailData.of(fixture.path).snapshot(original), false, "", false, "",
                fileItemSetOf(), false, false, recentFiles, if (recentFiles) original else null
            )
            val viewModel = FileListViewModel()
            val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)
            try {
                val restoration = scope.launch { viewModel.restoreState(saved) }
                drainUntil { restoration.isCompleted }
                val restoredScroll = checkNotNull(viewModel.pendingState)
                assertNotSame(original, restoredScroll)

                manager.onRestoreInstanceState(restoredScroll)
                manager.scrollToPosition(9)

                assertEquals(-1, anchor.getInt(restoredScroll))
                assertEquals(4, anchor.getInt(original))
            } finally {
                scope.cancel()
            }
        }
    }

    private fun state(path: Path) = FileListSavedState(
        TrailData.of(path), false, "", false, "", fileItemSetOf(), false, false
    )

    private fun drainUntil(completed: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!completed() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue("The restoration coroutine did not complete", completed())
    }

    private class BlockingPath {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val path = mock(Path::class.java)

        init {
            val attributes = mock(BasicFileAttributes::class.java)
            val provider = mock(FileSystemProvider::class.java) { invocation ->
                if (invocation.method.name == "readAttributes") attributes
                else RETURNS_DEFAULTS.answer(invocation)
            }
            val fileSystem = mock(FileSystem::class.java)
            `when`(path.fileSystem).thenReturn(fileSystem)
            `when`(fileSystem.provider()).thenReturn(provider)
            `when`(path.toRealPath()).thenAnswer {
                started.countDown()
                try {
                    release.await()
                } catch (exception: InterruptedException) {
                    interrupted.countDown()
                    throw exception
                }
                path
            }
        }
    }
}
