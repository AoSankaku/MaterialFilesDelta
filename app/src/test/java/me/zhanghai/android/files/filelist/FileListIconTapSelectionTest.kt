/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Activity
import android.app.Application
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.appcompat.view.ContextThemeWrapper
import java.text.Collator
import java8.nio.file.FileSystem
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.attribute.FileTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.app.defaultSharedPreferences
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.valueCompat
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class FileListIconTapSelectionTest {
    private val fixtures = mutableListOf<Fixture>()
    private var previousRemoteThumbnails = true
    private var previousLongClickOpens = false

    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
        previousRemoteThumbnails = Settings.READ_REMOTE_FILES_FOR_THUMBNAIL.valueCompat
        previousLongClickOpens = Settings.FILE_LIST_OPEN_ON_LONG_CLICK_WHILE_SELECTING.valueCompat
        Settings.READ_REMOTE_FILES_FOR_THUMBNAIL.putValue(false)
        Settings.FILE_LIST_OPEN_ON_LONG_CLICK_WHILE_SELECTING.putValue(false)
        clearIconSettings()
    }

    @After
    fun tearDown() {
        fixtures.forEach(Fixture::close)
        clearIconSettings()
        Settings.READ_REMOTE_FILES_FOR_THUMBNAIL.putValue(previousRemoteThumbnails)
        Settings.FILE_LIST_OPEN_ON_LONG_CLICK_WHILE_SELECTING.putValue(previousLongClickOpens)
    }

    @Test
    fun largeGridFolderIconStartsSelectionByDefault() {
        val folder = file(FOLDER)
        val fixture = fixture(listOf(folder), FileViewType.GRID)
        preview(fixture.bind(folder)).performClick()
        assertEquals(listOf(folder), fixture.listener.selected.toList())
        assertTrue(fixture.listener.opened.isEmpty())
    }

    @Test
    fun touchEventsOnTheLargeIconReachSelectionThroughThumbnailOverlays() {
        for (kind in KINDS) {
            val item = file(kind)
            val fixture = fixture(listOf(item), FileViewType.GRID)
            val holder = fixture.bind(item)
            val root = holder.itemLayout
            Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
                // Attached views post the click to the main queue, as on a real screen.
                controller.get().setContentView(root)
                root.measure(View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                root.layout(0, 0, root.measuredWidth, root.measuredHeight)
                val iconArea = preview(holder)
                assertTrue(iconArea.width > 0 && iconArea.height > 0)
                val bounds = Rect(0, 0, iconArea.width, iconArea.height)
                root.offsetDescendantRectToMyCoords(iconArea, bounds)
                val now = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(now, now + 20, action,
                        bounds.exactCenterX(), bounds.exactCenterY(), 0)
                    try { root.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(listOf(item), fixture.listener.selected.toList())
                assertTrue(fixture.listener.opened.isEmpty())
            }
        }
    }

    @Test
    fun iconTargetsExposeTheirCurrentFilenameAndPickerEnabledState() {
        for (viewType in FileViewType.entries) {
            val image = file(IMAGE)
            val folder = file(FOLDER)
            val fixture = fixture(listOf(image, folder), viewType)
            val holder = fixture.bind(image)
            Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
                // Android only initializes accessibility nodes for attached views.
                controller.get().setContentView(holder.itemLayout)
                for (area in areas(holder, viewType)) {
                    assertEquals(IMAGE.name, area.createAccessibilityNodeInfo().contentDescription)
                    assertTrue(area.createAccessibilityNodeInfo().isEnabled)
                }
                fixture.adapter.pickOptions = pickOptions()
                // Partial updates must also refresh disabled accessibility states.
                fixture.adapter.onBindViewHolder(holder, fixture.adapter.list.indexOf(image), listOf(Any()))
                for (area in areas(holder, viewType)) {
                    assertFalse(area.createAccessibilityNodeInfo().isEnabled)
                }
                fixture.rebind(holder, folder)
                for (area in areas(holder, viewType)) {
                    assertEquals(FOLDER.name, area.createAccessibilityNodeInfo().contentDescription)
                    assertTrue(area.createAccessibilityNodeInfo().isEnabled)
                }
            }
        }
    }

    @Test
    fun everyTypeSelectsFromBothIconAreasByDefaultAndRowTapStillOpens() {
        for (viewType in FileViewType.entries) {
            for (kind in KINDS) {
                val item = file(kind)
                val fixture = fixture(listOf(item), viewType)
                val holder = fixture.bind(item)
                for (area in areas(holder, viewType)) {
                    fixture.seed()
                    area.performClick()
                    assertEquals(listOf(item), fixture.listener.selected.toList())
                    assertTrue(fixture.listener.opened.isEmpty())
                }
                fixture.seed()
                holder.itemLayout.performClick()
                assertEquals(listOf(item), fixture.listener.opened)
                assertTrue(fixture.listener.selected.isEmpty())
            }
        }
    }

    @Test
    fun eachSwitchOnlyChangesItsOwnTypeInBothLayouts() {
        for (disabled in KINDS) {
            clearIconSettings()
            setEnabled(disabled, false)
            for (viewType in FileViewType.entries) {
                val files = KINDS.map(::file)
                val fixture = fixture(files, viewType)
                for ((kind, item) in KINDS.zip(files)) {
                    val holder = fixture.bind(item)
                    for (area in areas(holder, viewType)) {
                        fixture.seed()
                        fixture.listener.opened.clear()
                        area.performClick()
                        assertEquals(if (kind == disabled) listOf(item) else emptyList<FileItem>(),
                            fixture.listener.opened)
                        assertEquals(if (kind == disabled) emptyList<FileItem>() else listOf(item),
                            fixture.listener.selected.toList())
                    }
                }
            }
        }
    }

    @Test
    fun settingChangesApplyWithoutRebindingAndRecycledHoldersUseTheirCurrentType() {
        val image = file(IMAGE)
        val folder = file(FOLDER)
        val fixture = fixture(listOf(image, folder), FileViewType.GRID)
        val holder = fixture.bind(image)
        setEnabled(IMAGE, false)
        preview(holder).performClick()
        assertEquals(listOf(image), fixture.listener.opened)
        assertTrue(fixture.listener.selected.isEmpty())

        fixture.rebind(holder, folder)
        preview(holder).performClick()
        assertEquals(listOf(folder), fixture.listener.selected.toList())

        fixture.seed()
        setEnabled(FOLDER, false)
        preview(holder).performClick()
        assertEquals(listOf(image, folder), fixture.listener.opened)
        assertTrue(fixture.listener.selected.isEmpty())

        setEnabled(FOLDER, true)
        preview(holder).performClick()
        assertEquals(listOf(folder), fixture.listener.selected.toList())
    }

    @Test
    fun disablingEntryDoesNotStopIconTapsTogglingAnExistingSelection() {
        KINDS.forEach { setEnabled(it, false) }
        for (viewType in FileViewType.entries) {
            for (kind in KINDS) {
                val anchor = file(OTHER, "anchor.txt")
                val item = file(kind)
                val fixture = fixture(listOf(anchor, item), viewType)
                val holder = fixture.bind(item)
                for (area in areas(holder, viewType)) {
                    fixture.seed(anchor)
                    area.performClick()
                    assertTrue(item in fixture.listener.selected)
                    area.performClick()
                    assertEquals(listOf(anchor), fixture.listener.selected.toList())
                    assertTrue(fixture.listener.opened.isEmpty())
                }
            }
        }
    }

    @Test
    fun iconLongPressKeepsRangeSelectionWhenIconEntryIsOff() {
        setEnabled(OTHER, false)
        for (viewType in FileViewType.entries) {
            val files = listOf("a.txt", "b.txt", "c.txt").map { file(OTHER, it) }
            val fixture = fixture(files, viewType)
            val holder = fixture.bind(files.last())
            for (area in areas(holder, viewType)) {
                fixture.seed(files.first())
                assertTrue(area.performLongClick())
                assertEquals(files.toSet(), fixture.listener.selected.toSet())
                assertTrue(fixture.listener.opened.isEmpty())
            }
        }
    }

    @Test
    fun pickerGuardsStillRejectFilesAndAllowNavigationIntoUnselectableFolders() {
        for (enabled in listOf(true, false)) {
            KINDS.forEach { setEnabled(it, enabled) }
            for (viewType in FileViewType.entries) {
                val image = file(IMAGE)
                val folder = file(FOLDER)
                val fixture = fixture(listOf(image, folder), viewType)
                fixture.adapter.pickOptions = pickOptions()
                val imageHolder = fixture.bind(image)
                assertFalse(imageHolder.itemLayout.isEnabled)
                for (area in areas(imageHolder, viewType)) area.performClick()
                assertTrue(fixture.listener.opened.isEmpty())
                assertTrue(fixture.listener.selected.isEmpty())

                val folderHolder = fixture.bind(folder)
                for (area in areas(folderHolder, viewType)) {
                    fixture.listener.opened.clear()
                    area.performClick()
                    assertEquals(listOf(folder), fixture.listener.opened)
                    assertTrue(fixture.listener.selected.isEmpty())
                }
            }
        }
    }

    @Test
    fun iconSelectionHonorsSingleSelectionPickers() {
        for (viewType in FileViewType.entries) {
            val first = file(OTHER, "a.txt")
            val second = file(OTHER, "b.txt")
            val fixture = fixture(listOf(first, second), viewType)
            fixture.adapter.pickOptions = pickOptions()
            val holder = fixture.bind(second)
            for (area in areas(holder, viewType)) {
                fixture.seed(first)
                area.performClick()
                assertEquals(listOf(second), fixture.listener.selected.toList())
                assertTrue(fixture.listener.opened.isEmpty())
            }
        }
    }

    private fun fixture(files: List<FileItem>, viewType: FileViewType): Fixture {
        val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
        val listener = RecordingListener()
        val adapter = FileListAdapter(listener, scope).apply {
            this.viewType = viewType
            sortOptions = FileSortOptions(FileSortOptions.By.NAME, FileSortOptions.Order.ASCENDING, true)
            nameEllipsize = Settings.FILE_NAME_ELLIPSIZE.valueCompat
        }
        listener.adapter = adapter
        runBlocking { adapter.replaceListAndIsSearching(files, isSearching = true).join() }
        return Fixture(adapter, listener, scope).also(fixtures::add)
    }

    private fun file(kind: Kind, name: String = kind.name): FileItem {
        val path = mock(Path::class.java)
        val fileName = mock(Path::class.java)
        val fileSystem = mock(FileSystem::class.java)
        `when`(path.fileName).thenReturn(fileName)
        `when`(fileName.toString()).thenReturn(name)
        `when`(path.toString()).thenReturn("/fixture/$name")
        `when`(path.fileSystem).thenReturn(fileSystem)
        val attributes = mock(BasicFileAttributes::class.java)
        `when`(attributes.isDirectory).thenReturn(kind == FOLDER)
        `when`(attributes.lastModifiedTime()).thenReturn(FileTime.fromMillis(0))
        return FileItem(path, Collator.getInstance().getCollationKey(name), attributes,
            null, null, false, kind.mimeType)
    }

    private fun preview(holder: FileListAdapter.ViewHolder): View = holder.thumbnailImage.parent as View

    private fun areas(holder: FileListAdapter.ViewHolder, viewType: FileViewType): List<View> =
        if (viewType == FileViewType.GRID) listOf(holder.iconLayout, preview(holder))
        else listOf(holder.iconLayout)

    private fun setEnabled(kind: Kind, enabled: Boolean) {
        defaultSharedPreferences.edit().putBoolean(kind.key, enabled).commit()
    }

    private fun clearIconSettings() {
        defaultSharedPreferences.edit().apply { KINDS.forEach { remove(it.key) } }.commit()
    }

    private fun pickOptions() = PickOptions(
        PickOptions.Mode.OPEN_FILE, null, false, listOf(MimeType.TEXT_PLAIN), false, false
    )

    private class Fixture(
        val adapter: FileListAdapter,
        val listener: RecordingListener,
        private val scope: CoroutineScope
    ) {
        private val parent = FrameLayout(ContextThemeWrapper(
            RuntimeEnvironment.getApplication(), R.style.Theme_MaterialFiles
        ))

        fun bind(file: FileItem): FileListAdapter.ViewHolder {
            val position = adapter.list.indexOf(file)
            return adapter.onCreateViewHolder(parent, adapter.getItemViewType(position)).also {
                adapter.onBindViewHolder(it, position, emptyList())
            }
        }

        fun rebind(holder: FileListAdapter.ViewHolder, file: FileItem) {
            adapter.onBindViewHolder(holder, adapter.list.indexOf(file), emptyList())
        }

        fun seed(vararg files: FileItem) {
            listener.selected.clear()
            listener.selected.addAll(files)
            adapter.replaceSelectedFiles(listener.selected)
        }

        fun close() {
            adapter.clear()
            scope.cancel()
        }
    }

    private class RecordingListener : FileListAdapter.Listener by mock(FileListAdapter.Listener::class.java) {
        lateinit var adapter: FileListAdapter
        val selected = fileItemSetOf()
        val opened = mutableListOf<FileItem>()

        override fun clearSelectedFiles() {
            selected.clear()
            adapter.replaceSelectedFiles(selected)
        }

        override fun selectFile(file: FileItem, selected: Boolean) {
            if (selected) this.selected.add(file) else this.selected.remove(file)
            adapter.replaceSelectedFiles(this.selected)
        }

        override fun selectFiles(files: FileItemSet, selected: Boolean) {
            if (selected) this.selected.addAll(files) else this.selected.removeAll(files)
            adapter.replaceSelectedFiles(this.selected)
        }

        override fun openFile(file: FileItem) { opened.add(file) }
    }

    private data class Kind(val key: String, val name: String, val mimeType: MimeType)

    private companion object {
        val IMAGE = Kind("key_file_list_select_images_on_icon_tap", "image.png", MimeType("image/png"))
        val VIDEO = Kind("key_file_list_select_videos_on_icon_tap", "video.mp4", MimeType("video/mp4"))
        val OTHER = Kind("key_file_list_select_other_files_on_icon_tap", "file.txt", MimeType.TEXT_PLAIN)
        val FOLDER = Kind("key_file_list_select_folders_on_icon_tap", "folder", MimeType.DIRECTORY)
        val KINDS = listOf(IMAGE, VIDEO, OTHER, FOLDER)
    }
}
