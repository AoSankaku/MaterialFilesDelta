/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import androidx.recyclerview.widget.RecyclerView
import java.net.URI
import java.text.Collator
import java8.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class FileListAdapterViewTypeTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test
    fun recentFilesCanSwitchBothLayoutsWithoutLosingNewestFirstOrder() = runBlocking {
        verifyPresortedViewTypeChanges(recentFiles = true)
    }

    @Test
    fun searchResultsCanSwitchBothLayoutsWithoutLosingResultOrder() = runBlocking {
        verifyPresortedViewTypeChanges(recentFiles = false)
    }

    private suspend fun verifyPresortedViewTypeChanges(recentFiles: Boolean) {
        val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
        val adapter = FileListAdapter(mock(FileListAdapter.Listener::class.java), scope)
        try {
            adapter.viewType = FileViewType.GRID
            adapter.sortOptions = FileSortOptions(
                FileSortOptions.By.NAME, FileSortOptions.Order.ASCENDING, true
            )
            adapter.isShowingRecentFiles = recentFiles
            val files = listOf(file("z-newest.txt"), file("a-older.txt"))
            adapter.replaceListAndIsSearching(files, isSearching = true).join()
            val changes = LayoutChanges()
            adapter.registerAdapterDataObserver(changes)

            for (viewType in listOf(FileViewType.LIST, FileViewType.GRID)) {
                changes.notified = false
                adapter.viewType = viewType
                assertTrue("RecyclerView must be notified to replace the visible layout", changes.notified)
                assertEquals(files, adapter.list)
                for (index in files.indices) {
                    assertEquals(viewType.ordinal, adapter.getItemViewType(index))
                }
            }
            adapter.unregisterAdapterDataObserver(changes)
        } finally {
            adapter.clear()
            scope.cancel()
        }
    }

    private fun file(name: String) = FileItem(
        LinuxFileSystemProvider.getPath(URI.create("file:///$name")),
        Collator.getInstance().getCollationKeyForFileName(name),
        mock(BasicFileAttributes::class.java), null, null, false, MimeType.TEXT_PLAIN
    )

    private class LayoutChanges : RecyclerView.AdapterDataObserver() {
        var notified = false
        override fun onChanged() { notified = true }
        override fun onItemRangeChanged(positionStart: Int, itemCount: Int) { notified = true }
        override fun onItemRangeInserted(positionStart: Int, itemCount: Int) { notified = true }
        override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) { notified = true }
    }
}
