/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.os.Looper
import androidx.lifecycle.Observer
import java8.nio.file.Path
import java8.nio.file.Paths
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.common.FileChangeNotifications
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class FileListSearchRemovalTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test
    fun deletingSearchRootOrAncestorLeavesSearchForPaneRecovery() {
        listOf("/panes/parent/current", "/panes/parent").forEach { removed ->
            withSearch { viewModel ->
                FileChangeNotifications.removed(Paths.get(removed))
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse(viewModel.searchState.isSearching)
            }
        }
    }

    @Test
    fun deletingChildOrUnrelatedDirectoryKeepsSearch() {
        withSearch { viewModel ->
            FileChangeNotifications.removed(Paths.get("/panes/parent/current/child"))
            FileChangeNotifications.removed(Paths.get("/panes/other"))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(viewModel.searchState.isSearching)
        }
    }

    @Test
    fun queuedRemovalCannotAffectClearedViewModel() {
        withSearch { viewModel ->
            FileChangeNotifications.removed(Paths.get("/panes/parent"))
            clear(viewModel)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(viewModel.searchState.isSearching)
        }
    }

    private fun withSearch(block: (FileListViewModel) -> Unit) {
        val viewModel = FileListViewModel()
        val observer = Observer<Path> {}
        viewModel.currentPathLiveData.observeForever(observer)
        try {
            viewModel.resetTo(Paths.get("/panes/parent/current"))
            viewModel.search("needle")
            block(viewModel)
        } finally {
            clear(viewModel)
            viewModel.currentPathLiveData.removeObserver(observer)
        }
    }

    private fun clear(viewModel: FileListViewModel) {
        FileListViewModel::class.java.getDeclaredMethod("onCleared")
            .apply { isAccessible = true }.invoke(viewModel)
    }
}
