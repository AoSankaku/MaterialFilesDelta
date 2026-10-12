/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.widget.FrameLayout
import androidx.appcompat.view.ContextThemeWrapper
import androidx.preference.PreferenceManager
import java.net.URI
import java.text.Collator
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.attribute.FileTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.R
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.valueCompat
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class FileListAdapterRangeSelectionTest {
    private val fixtures = mutableListOf<Fixture>()

    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
        Settings.FILE_LIST_OPEN_ON_LONG_CLICK_WHILE_SELECTING.putValue(false)
    }

    @After
    fun tearDown() {
        fixtures.forEach(Fixture::close)
        fixtures.clear()
        Settings.FILE_LIST_OPEN_ON_LONG_CLICK_WHILE_SELECTING.putValue(false)
    }

    @Test
    fun defaultLongPressSelectsPressedItemAndDefaultSettingIsOff() {
        val application = RuntimeEnvironment.getApplication()
        PreferenceManager.getDefaultSharedPreferences(application).edit()
            .remove(application.getString(
                R.string.pref_key_file_list_open_on_long_click_while_selecting
            ))
            .commit()
        assertFalse(
            application.resources.getBoolean(
                R.bool.pref_default_value_file_list_open_on_long_click_while_selecting
            )
        )
        assertFalse(Settings.FILE_LIST_OPEN_ON_LONG_CLICK_WHILE_SELECTING.valueCompat)

        val a = file("a.txt")
        val b = file("b.txt")
        val c = file("c.txt")
        val fixture = fixture(listOf(a, b, c))

        fixture.longPress(1)

        assertEquals(listOf("b.txt"), fixture.selectedNames())
        assertTrue(fixture.listener.opened.isEmpty())
    }

    @Test
    fun rangeUsesNearestAnchorBothWaysAndEarlierAnchorOnTieWhileKeepingOutsideSelection() {
        val items = listOf("a.txt", "b.txt", "c.txt", "d.txt", "e.txt").map(::file)

        val left = fixture(items)
        left.seed(items[2], items[4])
        left.longPress(0)
        assertEquals(listOf("a.txt", "b.txt", "c.txt", "e.txt"), left.selectedNames())

        val right = fixture(items)
        right.seed(items[0], items[2])
        right.longPress(4)
        assertEquals(listOf("a.txt", "c.txt", "d.txt", "e.txt"), right.selectedNames())

        val tie = fixture(items)
        tie.seed(items[0], items[4])
        tie.longPress(2)
        assertEquals(listOf("a.txt", "b.txt", "c.txt", "e.txt"), tie.selectedNames())
    }

    @Test
    fun committedSortedOrderDefinesRangeAndSelectedLongPressIsANoOp() {
        val c = file("c.txt")
        val a = file("a.txt")
        val d = file("d.txt")
        val b = file("b.txt")
        val fixture = fixture(listOf(c, a, d, b))
        assertEquals(listOf(a, b, c, d), fixture.adapter.list)
        fixture.seed(c)

        fixture.longPress(0)

        assertEquals(listOf("a.txt", "b.txt", "c.txt"), fixture.selectedNames())
        assertFalse(d in fixture.listener.selected)
        val selectionChangeCount = fixture.listener.selectionChangeCount
        fixture.longPress(2)
        assertEquals(selectionChangeCount, fixture.listener.selectionChangeCount)
        assertEquals(listOf("a.txt", "b.txt", "c.txt"), fixture.selectedNames())
    }

    @Test
    fun searchAndRecentGridOrderDefinesRange() {
        val items = listOf("d.txt", "b.txt", "a.txt", "c.txt", "e.txt").map(::file)
        val fixture = fixture(
            items, isSearching = true, isRecent = true, viewType = FileViewType.GRID
        )
        fixture.seed(items[1])

        fixture.longPress(3)

        assertEquals(listOf("a.txt", "b.txt", "c.txt"), fixture.selectedNames())
        assertFalse(items[0] in fixture.listener.selected)
        assertFalse(items[4] in fixture.listener.selected)
    }

    @Test
    fun defaultRangeSelectionIncludesFoldersWithoutOpeningThem() {
        val a = file("a.txt")
        val folder = file("folder", isDirectory = true, mimeType = MimeType.DIRECTORY)
        val c = file("c.txt")
        val fixture = fixture(listOf(a, folder, c), isSearching = true)
        fixture.seed(a)

        fixture.longPress(fixture.adapter.list.indexOf(c))

        assertEquals(listOf("a.txt", "c.txt", "folder"), fixture.selectedNames())
        assertTrue(fixture.listener.opened.isEmpty())
    }

    @Test
    fun hiddenAnchorIsIgnoredAndStalePressedHolderDoesNotCreateARange() {
        val hiddenAnchor = file("hidden.txt", hidden = true)
        val a = file("a.txt")
        val b = file("b.txt")
        val c = file("c.txt")
        val filtered = fixture(listOf(hiddenAnchor, a, b, c), showHiddenFiles = false)
        filtered.seed(hiddenAnchor)

        filtered.longPress(1)

        assertEquals(listOf("b.txt", "hidden.txt"), filtered.selectedNames())

        val stale = fixture(listOf(a, b, c))
        stale.seed(a)
        val staleHolder = stale.bindHolder(1)
        stale.replaceDisplayedFiles(listOf(a, c))
        staleHolder.itemLayout.performLongClick()
        assertEquals(listOf("a.txt"), stale.selectedNames())
    }

    @Test
    fun enabledLegacySettingOpensPressedFolderWithoutChangingSelection() {
        val selected = file("selected.txt")
        val folder = file("folder", isDirectory = true, mimeType = MimeType.DIRECTORY)
        val fixture = fixture(listOf(selected, folder))
        fixture.seed(selected)
        Settings.FILE_LIST_OPEN_ON_LONG_CLICK_WHILE_SELECTING.putValue(true)

        fixture.longPress(fixture.adapter.list.indexOf(folder))

        assertEquals(listOf(folder), fixture.listener.opened)
        assertEquals(listOf("selected.txt"), fixture.selectedNames())
    }

    @Test
    fun pickerSingleSelectionClearsOldSelectionAndNeverTogglesSelectedItemOff() {
        val a = file("a.txt")
        val b = file("b.png", mimeType = MimeType("image/png"))
        val c = file("c.txt")
        val fixture = fixture(listOf(a, b, c))
        fixture.adapter.pickOptions = pickOptions(allowMultiple = false)
        fixture.seed(c)

        fixture.longPress(0)

        assertEquals(1, fixture.listener.clearSelectionCount)
        assertEquals(listOf("a.txt"), fixture.selectedNames())
        val selectionChangeCount = fixture.listener.selectionChangeCount
        fixture.longPress(0)
        assertEquals(selectionChangeCount, fixture.listener.selectionChangeCount)
        assertEquals(listOf("a.txt"), fixture.selectedNames())

        fixture.longPress(1)
        assertEquals(listOf("a.txt"), fixture.selectedNames())
    }

    @Test
    fun pickerMultipleRangeFiltersEveryItemAndNonselectableFoldersRemainNavigable() {
        val a = file("a.txt")
        val image = file("b.png", mimeType = MimeType("image/png"))
        val c = file("c.txt")
        val folder = file("folder", isDirectory = true, mimeType = MimeType.DIRECTORY)
        val d = file("d.txt")
        val fixture = fixture(listOf(a, image, c, folder, d), isSearching = true)
        fixture.adapter.pickOptions = pickOptions(allowMultiple = true)
        fixture.seed(d)

        // A nonselectable target cannot trigger a partial range.
        fixture.longPress(fixture.adapter.list.indexOf(image))
        assertEquals(listOf("d.txt"), fixture.selectedNames())

        fixture.longPress(fixture.adapter.list.indexOf(a))

        assertEquals(listOf("a.txt", "c.txt", "d.txt"), fixture.selectedNames())
        assertFalse(image in fixture.listener.selected)
        assertFalse(folder in fixture.listener.selected)

        fixture.listener.opened.clear()
        fixture.longPress(fixture.adapter.list.indexOf(folder))
        assertEquals(listOf(folder), fixture.listener.opened)
        assertEquals(listOf("a.txt", "c.txt", "d.txt"), fixture.selectedNames())
    }

    @Test
    fun pickerLongPressNavigatesToNonselectableDirectoryWhileSelectionExists() {
        val selected = file("selected.txt")
        val folder = file("folder", isDirectory = true, mimeType = MimeType.DIRECTORY)
        val fixture = fixture(listOf(selected, folder))
        fixture.adapter.pickOptions = pickOptions(allowMultiple = true)
        fixture.seed(selected)

        fixture.longPress(fixture.adapter.list.indexOf(folder))

        assertEquals(listOf(folder), fixture.listener.opened)
        assertEquals(listOf("selected.txt"), fixture.selectedNames())
    }

    private fun fixture(
        files: List<FileItem>,
        isSearching: Boolean = false,
        isRecent: Boolean = false,
        showHiddenFiles: Boolean = true,
        viewType: FileViewType = FileViewType.LIST
    ): Fixture {
        val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
        val listener = RecordingListener()
        val adapter = FileListAdapter(listener, scope).apply {
            this.viewType = viewType
            sortOptions = FileSortOptions(
                FileSortOptions.By.NAME, FileSortOptions.Order.ASCENDING, true
            )
            nameEllipsize = Settings.FILE_NAME_ELLIPSIZE.valueCompat
            isShowingRecentFiles = isRecent
        }
        listener.adapter = adapter
        runBlocking {
            adapter.replaceListAndIsSearching(
                files, isSearching, showHiddenFiles = showHiddenFiles
            ).join()
        }
        return Fixture(adapter, listener, scope).also(fixtures::add)
    }

    private fun file(
        name: String,
        isDirectory: Boolean = false,
        hidden: Boolean = false,
        mimeType: MimeType = MimeType.TEXT_PLAIN
    ): FileItem {
        val attributes = mock(BasicFileAttributes::class.java).apply {
            org.mockito.Mockito.`when`(this.isDirectory).thenReturn(isDirectory)
            org.mockito.Mockito.`when`(this.isSymbolicLink).thenReturn(false)
            org.mockito.Mockito.`when`(lastModifiedTime()).thenReturn(FileTime.fromMillis(0))
        }
        val path = LinuxFileSystemProvider.getPath(URI.create("file:///$name"))
        return FileItem(
            path, Collator.getInstance().getCollationKey(name), attributes, null, null, hidden,
            mimeType
        )
    }

    private fun pickOptions(allowMultiple: Boolean) = PickOptions(
        PickOptions.Mode.OPEN_FILE, null, false, listOf(MimeType.TEXT_PLAIN), false, allowMultiple
    )

    private class Fixture(
        val adapter: FileListAdapter,
        val listener: RecordingListener,
        private val scope: CoroutineScope
    ) {
        private val parent = FrameLayout(
            ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_MaterialFiles)
        )

        fun seed(vararg files: FileItem) {
            listener.selected.clear()
            listener.selected.addAll(files)
            adapter.replaceSelectedFiles(listener.selected)
        }

        fun longPress(position: Int) {
            bindHolder(position).itemLayout.performLongClick()
        }

        fun bindHolder(position: Int): FileListAdapter.ViewHolder {
            val holder = adapter.onCreateViewHolder(parent, adapter.getItemViewType(position))
            adapter.onBindViewHolder(holder, position, emptyList())
            return holder
        }

        fun replaceDisplayedFiles(files: List<FileItem>) {
            runBlocking { adapter.replaceListAndIsSearching(files, isSearching = true).join() }
        }

        fun selectedNames(): List<String> = listener.selected.map { it.name }.sorted()

        fun close() {
            adapter.clear()
            scope.cancel()
        }
    }

    private class RecordingListener : FileListAdapter.Listener by mock(
        FileListAdapter.Listener::class.java
    ) {
        lateinit var adapter: FileListAdapter
        val selected = fileItemSetOf()
        val opened = mutableListOf<FileItem>()
        var selectionChangeCount = 0
        var clearSelectionCount = 0

        override fun clearSelectedFiles() {
            ++clearSelectionCount
            selected.clear()
            adapter.replaceSelectedFiles(selected)
        }

        override fun selectFile(file: FileItem, selected: Boolean) {
            ++selectionChangeCount
            if (selected) this.selected.add(file) else this.selected.remove(file)
            adapter.replaceSelectedFiles(this.selected)
        }

        override fun selectFiles(files: FileItemSet, selected: Boolean) {
            ++selectionChangeCount
            if (selected) this.selected.addAll(files) else this.selected.removeAll(files)
            adapter.replaceSelectedFiles(this.selected)
        }

        override fun openFile(file: FileItem) {
            opened.add(file)
        }
    }
}
