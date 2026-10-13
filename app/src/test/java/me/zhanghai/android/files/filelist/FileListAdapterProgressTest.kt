/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class FileListAdapterProgressTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test
    fun growingSnapshotsDisplayRowsWithSortingAndHiddenFiltering() = runBlocking {
        val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
        val adapter = FileListAdapter(mock(FileListAdapter.Listener::class.java), scope)
        try {
            adapter.sortOptions = FileSortOptions(
                FileSortOptions.By.NAME, FileSortOptions.Order.ASCENDING, true
            )
            val last = file("z.txt")
            val hidden = file(".hidden", hidden = true)
            val folder = file("folder", directory = true)
            val first = file("a.txt")
            var committed = emptyList<FileItem>()

            adapter.replaceListAndIsSearching(
                listOf(last, hidden), isSearching = false, showHiddenFiles = false
            ) { committed = it }.join()
            assertEquals(1, adapter.itemCount)
            assertEquals(listOf(last), committed)

            adapter.replaceListAndIsSearching(
                listOf(last, hidden, folder, first), isSearching = false, showHiddenFiles = false
            ) { committed = it }.join()
            assertEquals(3, adapter.itemCount)
            assertEquals(listOf(folder, first, last), adapter.list)
            assertEquals(adapter.list, committed)
        } finally {
            adapter.clear()
            scope.cancel()
        }
    }

    private fun file(name: String, directory: Boolean = false, hidden: Boolean = false): FileItem {
        val attributes = mock(BasicFileAttributes::class.java)
        `when`(attributes.isDirectory).thenReturn(directory)
        return FileItem(
            LinuxFileSystemProvider.getPath(URI.create("file:///$name")),
            Collator.getInstance().getCollationKeyForFileName(name), attributes,
            null, null, hidden, if (directory) MimeType.DIRECTORY else MimeType.TEXT_PLAIN
        )
    }
}
