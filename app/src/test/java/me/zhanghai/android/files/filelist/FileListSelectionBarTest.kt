/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.ActionMenuView
import androidx.appcompat.widget.Toolbar
import androidx.lifecycle.Lifecycle
import com.leinardi.android.speeddial.SpeedDialOverlayLayout
import com.leinardi.android.speeddial.SpeedDialView
import java.text.Collator
import java8.nio.file.Path
import java8.nio.file.Paths
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.filelist.getCollationKeyForFileName
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import me.zhanghai.android.files.ui.ToolbarActionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class FileListSelectionBarTest {
    class HostActivity : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_MaterialFiles)
            super.onCreate(savedInstanceState)
        }
    }

    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        val application = RuntimeEnvironment.getApplication()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, application)
        shadowOf(application).grantPermissions(
            "me.zhanghai.android.files.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        )
    }

    @Test
    fun creationMenuShowsOnlyItsOwnPaneOverlay() {
        Robolectric.buildActivity(HostActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            val host = FrameLayout(activity)
            activity.setContentView(host)
            val firstPane = FileListFragment().onCreateView(activity.layoutInflater, host, null)
            val secondPane = FileListFragment().onCreateView(activity.layoutInflater, host, null)
            host.addView(firstPane)
            host.addView(secondPane)

            val firstOverlay = firstPane.findViewById<SpeedDialOverlayLayout>(
                R.id.speedDialOverlayLayout
            )
            val secondOverlay = secondPane.findViewById<SpeedDialOverlayLayout>(
                R.id.speedDialOverlayLayout
            )
            val menu = secondPane.findViewById<SpeedDialView>(R.id.speedDialView)
            menu.inflate(R.menu.file_list_speed_dial)
            menu.toggle(false)

            assertEquals(View.GONE, firstOverlay.visibility)
            assertEquals(View.VISIBLE, secondOverlay.visibility)
            assertNotNull(secondOverlay.background)
            secondOverlay.performClick()
            assertFalse(menu.isOpen)
        }
    }

    @Test
    fun selectionActionsAreOnBottomToolbarWithDynamicRenameTitle() {
        val pendingPaste = file("/source/pending.txt")
        val fixture = Fixture(PasteState(copy = true, files = fileItemSetOf(pendingPaste)))
        try {
            val first = file("/current/first.txt")
            val second = file("/current/second.txt")
            fixture.select(fileItemSetOf(first, second))

            val selectionMenu = fixture.bottomToolbar.menu
            assertEquals(4, selectionMenu.size())
            listOf(R.id.action_cut, R.id.action_copy, R.id.action_delete, R.id.action_rename)
                .forEach { assertTrue(selectionMenu.findItem(it).isVisible) }
            assertNull(fixture.bottomToolbar.title)
            assertEquals(
                fixture.activity.getString(R.string.file_list_select_title_format, 2),
                fixture.overlayToolbar.title
            )
            listOf(R.id.action_cut, R.id.action_copy, R.id.action_delete, R.id.action_rename)
                .forEach { assertNull(fixture.overlayToolbar.menu.findItem(it)) }
            listOf(
                R.id.action_extract, R.id.action_archive, R.id.action_share, R.id.action_select_all
            )
                .forEach { assertNotNull(fixture.overlayToolbar.menu.findItem(it)) }
            assertEquals(
                fixture.activity.getString(R.string.batch_rename_title),
                selectionMenu.findItem(R.id.action_rename).title
            )
            assertFourActionsFitAt320Dp(fixture.bottomToolbar)

            fixture.select(fileItemSetOf(first))
            assertEquals(
                fixture.activity.getString(R.string.rename),
                fixture.bottomToolbar.menu.findItem(R.id.action_rename).title
            )
            assertEquals(
                fixture.activity.getString(R.string.file_list_select_title_format, 1),
                fixture.overlayToolbar.title
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun cancellingSelectionRestoresPendingPasteWithoutClearingIt() {
        val pendingPaste = file("/source/pending.txt")
        val pasteState = PasteState(copy = true, files = fileItemSetOf(pendingPaste))
        val fixture = Fixture(pasteState)
        try {
            fixture.select(fileItemSetOf(file("/current/selected.txt")))
            assertNotNull(fixture.bottomToolbar.menu.findItem(R.id.action_cut))
            assertNull(fixture.bottomToolbar.menu.findItem(R.id.action_paste))

            invokeFragmentMethod(fixture.fragment, "onBottomToolbarNavigationIconClicked")
            fixture.select(fileItemSetOf()) // Deliver the selectedFilesLiveData update.

            assertNotNull(fixture.bottomToolbar.menu.findItem(R.id.action_paste))
            assertEquals(
                fixture.activity.getString(R.string.paste),
                fixture.bottomToolbar.menu.findItem(R.id.action_paste).title
            )
            assertEquals(fileItemSetOf(pendingPaste), fixture.viewModel.pasteState.files)
            verify(fixture.viewModel, never()).clearPasteState()
        } finally {
            fixture.close()
        }
    }

    @Test
    fun renameMenuOpensExistingBatchRenameDialog() {
        val fixture = Fixture()
        try {
            fixture.select(
                fileItemSetOf(file("/current/first.txt"), file("/current/second.txt"))
            )

            assertTrue(
                fixture.bottomToolbar.menu.performIdentifierAction(R.id.action_rename, 0)
            )
            fixture.fragment.childFragmentManager.executePendingTransactions()

            assertTrue(
                fixture.fragment.childFragmentManager.fragments.any {
                    it is BatchRenameDialogFragment
                }
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun readOnlyArchiveAndMixedParentSelectionsKeepRenameRestrictions() {
        val fixture = Fixture()
        try {
            val archiveEntry = Paths.get("/selection-test.zip")
                .createArchiveRootPath().resolve("inside.txt")
            fixture.select(fileItemSetOf(file(archiveEntry)))

            val archiveMenu = fixture.bottomToolbar.menu
            assertFalse(archiveMenu.findItem(R.id.action_cut).isVisible)
            assertFalse(archiveMenu.findItem(R.id.action_delete).isVisible)
            assertTrue(archiveMenu.findItem(R.id.action_copy).isVisible)
            assertEquals(
                fixture.activity.getString(R.string.file_list_select_action_extract),
                archiveMenu.findItem(R.id.action_copy).title
            )
            assertFalse(archiveMenu.findItem(R.id.action_rename).isVisible)

            fixture.select(fileItemSetOf(file("/left/first.txt"), file("/right/second.txt")))
            assertFalse(fixture.bottomToolbar.menu.findItem(R.id.action_rename).isVisible)
        } finally {
            fixture.close()
        }
    }

    private inner class Fixture(pasteState: PasteState = PasteState()) {
        val controller: ActivityController<HostActivity> =
            Robolectric.buildActivity(HostActivity::class.java).setup()
        val activity = controller.get()
        val fragment = FileListFragment()
        val viewModel = mock(FileListViewModel::class.java)
        var selectedFiles = fileItemSetOf()
        private val binding: Any

        val overlayToolbar: Toolbar
        val bottomToolbar: Toolbar
        val bottomActionMode: ToolbarActionMode

        init {
            activity.supportFragmentManager.beginTransaction()
                .add(fragment, "selection-bar-test")
                .setMaxLifecycle(fragment, Lifecycle.State.CREATED)
                .commitNow()

            `when`(viewModel.selectedFiles).thenAnswer { selectedFiles }
            `when`(viewModel.pickOptions).thenReturn(null)
            `when`(viewModel.currentPath).thenReturn(Paths.get("/current"))
            `when`(viewModel.searchState).thenReturn(SearchState(false, ""))
            `when`(viewModel.isShowingRecentFiles).thenReturn(false)
            `when`(viewModel.pasteState).thenReturn(pasteState)
            doAnswer {
                selectedFiles = fileItemSetOf()
                null
            }.`when`(viewModel).clearSelectedFiles()

            setFragmentField(fragment, "viewModel\$delegate", lazy { viewModel })

            binding = inflateBinding(activity)
            setFragmentField(fragment, "binding", binding)

            overlayToolbar = bindingView(binding, "overlayToolbar") as Toolbar
            bottomToolbar = bindingView(binding, "bottomToolbar") as Toolbar
            val bottomBar = bindingView(binding, "bottomBarLayout") as ViewGroup
            setFragmentField(
                fragment, "overlayActionMode",
                TestToolbarActionMode(overlayToolbar, overlayToolbar)
            )
            bottomActionMode = TestToolbarActionMode(bottomBar, bottomToolbar)
            setFragmentField(fragment, "bottomActionMode", bottomActionMode)
            setFragmentField(fragment, "adapter", mock(FileListAdapter::class.java))
        }

        fun select(files: FileItemSet) {
            selectedFiles = files
            invokeFragmentMethod(fragment, "onSelectedFilesChanged", FileItemSet::class.java, files)
        }

        fun close() {
            controller.pause().stop().destroy()
        }
    }

    private class TestToolbarActionMode(bar: ViewGroup, toolbar: Toolbar) :
        ToolbarActionMode(bar, toolbar) {
        override fun show(bar: ViewGroup, animate: Boolean) {
            bar.visibility = View.VISIBLE
        }

        override fun hide(bar: ViewGroup, animate: Boolean) {
            bar.visibility = View.GONE
        }
    }

    private fun inflateBinding(activity: AppCompatActivity): Any {
        val bindingClass = FileListFragment::class.java.declaredClasses
            .single { it.simpleName == "Binding" }
        val companion = bindingClass.getDeclaredField("Companion").apply { isAccessible = true }
            .get(null)
        val inflate = companion.javaClass.declaredMethods
            .single { it.name == "inflate" && it.parameterTypes.size == 3 }
            .apply { isAccessible = true }
        return inflate.invoke(companion, activity.layoutInflater, null, false)
    }

    private fun bindingView(binding: Any, propertyName: String): Any {
        val getterName = "get" + propertyName.replaceFirstChar { it.uppercase() }
        return binding.javaClass.getDeclaredMethod(getterName).apply { isAccessible = true }
            .invoke(binding)
    }

    private fun setFragmentField(fragment: FileListFragment, name: String, value: Any) {
        FileListFragment::class.java.getDeclaredField(name).apply { isAccessible = true }
            .set(fragment, value)
    }

    private fun invokeFragmentMethod(
        fragment: FileListFragment,
        name: String,
        parameterType: Class<*>,
        parameter: Any
    ) {
        FileListFragment::class.java.getDeclaredMethod(name, parameterType)
            .apply { isAccessible = true }
            .invoke(fragment, parameter)
    }

    private fun invokeFragmentMethod(fragment: FileListFragment, name: String) {
        FileListFragment::class.java.getDeclaredMethod(name)
            .apply { isAccessible = true }
            .invoke(fragment)
    }

    private fun assertFourActionsFitAt320Dp(toolbar: Toolbar) {
        val width = (320 * toolbar.resources.displayMetrics.density).toInt()
        val height = (96 * toolbar.resources.displayMetrics.density).toInt()
        toolbar.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST)
        )
        toolbar.layout(0, 0, width, toolbar.measuredHeight)
        val actionMenuView = (0 until toolbar.childCount)
            .map(toolbar::getChildAt)
            .filterIsInstance<ActionMenuView>()
            .single()
        assertEquals(4, actionMenuView.childCount)
        (0 until actionMenuView.childCount).forEach { index ->
            val child = actionMenuView.getChildAt(index)
            assertTrue("Action $index should have a width", child.width > 0)
            assertTrue("Action $index should start inside the menu", child.left >= 0)
            assertTrue("Action $index should fit inside the menu", child.right <= actionMenuView.width)
        }
    }

    private fun file(path: String): FileItem = file(Paths.get(path))

    private fun file(path: Path): FileItem {
        val name = path.fileName.toString()
        return FileItem(
            path,
            Collator.getInstance().getCollationKeyForFileName(name),
            mock(BasicFileAttributes::class.java),
            null,
            null,
            false,
            MimeType.GENERIC
        )
    }
}
