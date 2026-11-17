/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.textfield.TextInputLayout
import java.net.URI
import java.text.Collator
import java.util.concurrent.TimeUnit
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider
import me.zhanghai.android.files.util.putArgs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.doReturn
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class BatchRenameDialogFragmentTest {
    class Host : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_MaterialFiles)
            super.onCreate(savedInstanceState)
        }
    }

    class RenameHostFragment : Fragment(), BatchRenameDialogFragment.Listener {
        var renamed: Pair<List<FileItem>, List<String>>? = null
        override fun getBatchRenameExistingNames(): Set<String> = emptySet()
        override fun renameFiles(files: FileItemSet, newNames: List<String>) {
            renamed = files.toList() to newNames
        }
    }

    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        val application = RuntimeEnvironment.getApplication()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, application)
    }

    @Test
    fun mixedFilesAndFoldersKeepSelectionOrderForPreviewAndApply() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val parent = RenameHostFragment()
            controller.get().supportFragmentManager.beginTransaction()
                .add(parent, "rename-host").commitNow()
            val files = fileItemSetOf(file("zeta.txt"), file("middle.folder", true), file("alpha.txt"))
            val dialog = showDialog(parent, files)
            dialog.requireDialog().findViewById<View>(R.id.templateModeRadio).performClick()
            await(dialog) { isApplyEnabled(dialog) }
            assertEquals(listOf("zeta.txt", "middle.folder", "alpha.txt"), originalNames(dialog))
            assertEquals(listOf("File_001.txt", "File_002", "File_003.txt"), previewNames(dialog))
            (dialog.requireDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            assertEquals(listOf("zeta.txt", "middle.folder", "alpha.txt"), parent.renamed?.first?.map { it.name })
            assertEquals(listOf("File_001.txt", "File_002", "File_003.txt"), parent.renamed?.second)
        }
    }

    @Test
    fun manuallyReorderingAFolderAcrossAFileSurvivesRotationAndApply() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            var parent = RenameHostFragment()
            controller.get().supportFragmentManager.beginTransaction()
                .add(parent, "rename-host").commitNow()
            var dialog = showDialog(parent,
                fileItemSetOf(file("zeta.txt"), file("middle.folder", true), file("alpha.txt")))
            dialog.requireDialog().findViewById<View>(R.id.templateModeRadio).performClick()
            await(dialog) { isApplyEnabled(dialog) }
            originalNames(dialog)
            val recycler = dialog.requireDialog().findViewById<RecyclerView>(R.id.previewList)
            recycler.findViewHolderForAdapterPosition(1)!!.itemView
                .findViewById<View>(R.id.moveUpButton).performClick()
            await(dialog) { isApplyEnabled(dialog) && originalNames(dialog).first() == "middle.folder" }
            controller.recreate()
            parent = controller.get().supportFragmentManager.findFragmentByTag("rename-host") as RenameHostFragment
            dialog = parent.childFragmentManager.findFragmentByTag(DIALOG_TAG) as BatchRenameDialogFragment
            await(dialog) { isApplyEnabled(dialog) }
            assertEquals(listOf("middle.folder", "zeta.txt", "alpha.txt"), originalNames(dialog))
            assertEquals(listOf("File_001", "File_002.txt", "File_003.txt"), previewNames(dialog))
            (dialog.requireDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            assertEquals(listOf("middle.folder", "zeta.txt", "alpha.txt"), parent.renamed?.first?.map { it.name })
            assertEquals(listOf("File_001", "File_002.txt", "File_003.txt"), parent.renamed?.second)
        }
    }

    @Test
    fun defaultTemplateAndCounterButtonUseShortSyntax() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val parent = RenameHostFragment()
            controller.get().supportFragmentManager.beginTransaction()
                .add(parent, "rename-host").commitNow()
            val dialog = showDialog(parent, fileItemSetOf(file("alpha.txt"), file("beta.txt")))
            dialog.requireDialog().findViewById<View>(R.id.templateModeRadio).performClick()
            val edit = dialog.requireDialog().findViewById<android.widget.EditText>(R.id.templateEdit)
            assertEquals("File_[n]", edit.text.toString())
            await(dialog) { isApplyEnabled(dialog) }
            assertEquals(listOf("File_001.txt", "File_002.txt"), previewNames(dialog))
            edit.setText("Trip_")
            edit.setSelection(edit.length())
            dialog.requireDialog().findViewById<View>(R.id.insertCounterButton).performClick()
            assertEquals("Trip_[n]", edit.text.toString())
        }
    }

    @Test
    fun counterFieldsUpdatePreviewAndSurviveRecreation() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            var parent = RenameHostFragment()
            controller.get().supportFragmentManager.beginTransaction()
                .add(parent, "rename-host").commitNow()
            var dialog = showDialog(parent, fileItemSetOf(file("alpha.txt"), file("beta.txt")))
            dialog.requireDialog().findViewById<View>(R.id.templateModeRadio).performClick()
            edit(dialog, R.id.counterStartEdit).setText("10")
            edit(dialog, R.id.counterIncrementEdit).setText("2")
            edit(dialog, R.id.counterPaddingEdit).setText("4")
            await(dialog) { isApplyEnabled(dialog) }
            assertEquals(listOf("File_0010.txt", "File_0012.txt"), previewNames(dialog))

            controller.recreate()
            parent = controller.get().supportFragmentManager.findFragmentByTag("rename-host")
                as RenameHostFragment
            dialog = parent.childFragmentManager.findFragmentByTag(DIALOG_TAG)
                as BatchRenameDialogFragment
            await(dialog) { isApplyEnabled(dialog) }
            assertEquals("10", edit(dialog, R.id.counterStartEdit).text.toString())
            assertEquals("2", edit(dialog, R.id.counterIncrementEdit).text.toString())
            assertEquals("4", edit(dialog, R.id.counterPaddingEdit).text.toString())
            assertEquals(listOf("File_0010.txt", "File_0012.txt"), previewNames(dialog))
            (dialog.requireDialog() as AlertDialog)
                .getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            assertEquals(listOf("File_0010.txt", "File_0012.txt"), parent.renamed?.second)
        }
    }

    @Test
    fun invalidCounterFieldsBlockApplyAndRecoverOrAreIgnoredWithoutCounter() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val parent = RenameHostFragment()
            controller.get().supportFragmentManager.beginTransaction()
                .add(parent, "rename-host").commitNow()
            val dialog = showDialog(parent, fileItemSetOf(file("alpha.txt"), file("beta.txt")))
            dialog.requireDialog().findViewById<View>(R.id.templateModeRadio).performClick()
            await(dialog) { isApplyEnabled(dialog) }
            val invalidFields = listOf(
                Triple(R.id.counterStartEdit, R.id.counterStartLayout, ""),
                Triple(R.id.counterIncrementEdit, R.id.counterIncrementLayout, "0"),
                Triple(R.id.counterPaddingEdit, R.id.counterPaddingLayout, "21")
            )
            for ((editId, layoutId, invalidText) in invalidFields) {
                val field = edit(dialog, editId)
                val previousText = field.text.toString()
                field.setText(invalidText)
                assertFalse("An edited preview must not be applied", isApplyEnabled(dialog))
                await(dialog) {
                    dialog.requireDialog().findViewById<TextInputLayout>(layoutId).error != null
                }
                assertFalse(isApplyEnabled(dialog))
                field.setText(previousText)
                await(dialog) { isApplyEnabled(dialog) }
                assertEquals(null,
                    dialog.requireDialog().findViewById<TextInputLayout>(layoutId).error)
            }
            edit(dialog, R.id.counterStartEdit).setText("")
            edit(dialog, R.id.templateEdit).setText("[name]_renamed")
            await(dialog) { isApplyEnabled(dialog) }
            assertEquals(View.GONE,
                dialog.requireDialog().findViewById<View>(R.id.counterFields).visibility)
            assertEquals(listOf("alpha_renamed.txt", "beta_renamed.txt"), previewNames(dialog))
            edit(dialog, R.id.templateEdit).setText("[n]")
            await(dialog) {
                dialog.requireDialog().findViewById<TextInputLayout>(R.id.counterStartLayout)
                    .error != null
            }
            assertFalse(isApplyEnabled(dialog))
        }
    }

    @Test
    fun tokenButtonsReplaceSelectionInActiveModeAndDoNotWriteIntoCounterField() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val parent = RenameHostFragment()
            controller.get().supportFragmentManager.beginTransaction()
                .add(parent, "rename-host").commitNow()
            val dialog = showDialog(parent, fileItemSetOf(file("alpha.txt"), file("beta.txt")))
            val buttons = listOf(R.id.insertCounterButton to "[n]",
                R.id.insertNameButton to "[name]", R.id.insertDateButton to "[date]",
                R.id.insertTimeButton to "[time]")
            for ((buttonId, token) in buttons) {
                for ((start, end) in listOf(7 to 10, 10 to 7)) {
                    val replacement = edit(dialog, R.id.replacementEdit)
                    replacement.setText("prefix_old_suffix")
                    replacement.setSelection(start, end)
                    dialog.requireDialog().findViewById<View>(buttonId).performClick()
                    assertEquals("prefix_${token}_suffix", replacement.text.toString())
                    assertEquals(7 + token.length, replacement.selectionStart)
                }
            }
            dialog.requireDialog().findViewById<View>(R.id.templateModeRadio).performClick()
            val template = edit(dialog, R.id.templateEdit)
            template.setText("Trip_[n]")
            template.setSelection(0, 4)
            edit(dialog, R.id.counterStartEdit).requestFocus()
            dialog.requireDialog().findViewById<View>(R.id.insertNameButton).performClick()
            assertEquals("[name]_[n]", template.text.toString())
            assertEquals("1", edit(dialog, R.id.counterStartEdit).text.toString())
            edit(dialog, R.id.counterStartEdit).setText("7")
            dialog.requireDialog().findViewById<View>(R.id.replaceModeRadio).performClick()
            dialog.requireDialog().findViewById<View>(R.id.templateModeRadio).performClick()
            assertEquals("7", edit(dialog, R.id.counterStartEdit).text.toString())
        }
    }

    private fun edit(dialog: BatchRenameDialogFragment, id: Int): EditText =
        dialog.requireDialog().findViewById(id)

    @Test
    fun reorderUpdatesCounterOrderAndSurvivesStopStartAndRecreation() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            var parent = RenameHostFragment()
            host.supportFragmentManager.beginTransaction().add(parent, "rename-host").commitNow()
            showDialog(parent, fileItemSetOf(file("alpha.txt"), file("beta.txt"), file("gamma.txt")))
            var dialog = parent.childFragmentManager.findFragmentByTag(DIALOG_TAG)
                as BatchRenameDialogFragment

            dialog.requireDialog().findViewById<View>(R.id.templateModeRadio).performClick()
            dialog.requireDialog().findViewById<android.widget.EditText>(R.id.templateEdit)
                .setText("File_\${start=1;padding=3}")
            await(dialog) { isApplyEnabled(dialog) }
            assertEquals(
                listOf("File_001.txt", "File_002.txt", "File_003.txt"),
                previewNames(dialog)
            )

            val recyclerView = dialog.requireDialog().findViewById<RecyclerView>(R.id.previewList)
            val firstRow = requireNotNull(recyclerView.findViewHolderForAdapterPosition(0))
            firstRow.itemView.findViewById<View>(R.id.moveDownButton).performClick()
            await(dialog) {
                isApplyEnabled(dialog) &&
                    originalNames(dialog) == listOf("beta.txt", "alpha.txt", "gamma.txt")
            }
            assertEquals(
                listOf("File_001.txt", "File_002.txt", "File_003.txt"),
                previewNames(dialog)
            )

            controller.pause().stop().start().resume()
            dialog = parent.childFragmentManager.findFragmentByTag(DIALOG_TAG)
                as BatchRenameDialogFragment
            await(dialog) { isApplyEnabled(dialog) }

            controller.recreate()
            parent = controller.get().supportFragmentManager.findFragmentByTag("rename-host")
                as RenameHostFragment
            dialog = parent.childFragmentManager.findFragmentByTag(DIALOG_TAG)
                as BatchRenameDialogFragment
            await(dialog) { isApplyEnabled(dialog) }
            assertEquals(listOf("beta.txt", "alpha.txt", "gamma.txt"), originalNames(dialog))
            assertEquals(
                listOf("File_001.txt", "File_002.txt", "File_003.txt"),
                previewNames(dialog)
            )
        }
    }

    @Test
    fun duplicatePreviewDisablesApply() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val parent = RenameHostFragment()
            host.supportFragmentManager.beginTransaction().add(parent, "rename-host").commitNow()
            val dialog = showDialog(parent, fileItemSetOf(file("alpha.txt"), file("beta.txt")))

            dialog.requireDialog().findViewById<View>(R.id.templateModeRadio).performClick()
            dialog.requireDialog().findViewById<android.widget.EditText>(R.id.templateEdit)
                .setText("same")
            await(dialog) {
                layoutRecyclerView(dialog)
                val recyclerView = dialog.requireDialog().findViewById<RecyclerView>(R.id.previewList)
                recyclerView.findViewHolderForAdapterPosition(0)?.itemView
                    ?.findViewById<View>(R.id.previewError)?.visibility == View.VISIBLE
            }
            assertFalse(isApplyEnabled(dialog))
        }
    }

    @Test
    fun applyAfterStopAndStartDispatchesCurrentRename() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val parent = RenameHostFragment()
            host.supportFragmentManager.beginTransaction().add(parent, "rename-host").commitNow()
            val dialog = showDialog(parent, fileItemSetOf(file("alpha.txt"), file("beta.txt")))
            dialog.requireDialog().findViewById<View>(R.id.templateModeRadio).performClick()
            dialog.requireDialog().findViewById<android.widget.EditText>(R.id.templateEdit)
                .setText("after_\${start=1;padding=2}")
            await(dialog) { isApplyEnabled(dialog) }

            controller.pause().stop().start().resume()
            await(dialog) { isApplyEnabled(dialog) }
            (dialog.requireDialog() as AlertDialog)
                .getButton(AlertDialog.BUTTON_POSITIVE).performClick()

            assertEquals(listOf("alpha.txt", "beta.txt"), parent.renamed?.first?.map { it.name })
            assertEquals(listOf("after_01.txt", "after_02.txt"), parent.renamed?.second)
        }
    }

    private fun showDialog(parent: RenameHostFragment, files: FileItemSet): BatchRenameDialogFragment {
        val dialog = BatchRenameDialogFragment().putArgs(BatchRenameDialogFragment.Args(files))
        dialog.showNow(parent.childFragmentManager, DIALOG_TAG)
        return dialog
    }

    private fun await(dialog: BatchRenameDialogFragment, condition: () -> Boolean) {
        repeat(120) {
            shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue("Timed out waiting for batch rename preview", condition())
    }

    private fun previewNames(dialog: BatchRenameDialogFragment): List<String> =
        rowTexts(dialog, R.id.previewName)

    private fun originalNames(dialog: BatchRenameDialogFragment): List<String> =
        rowTexts(dialog, R.id.originalName)

    private fun rowTexts(dialog: BatchRenameDialogFragment, viewId: Int): List<String> {
        shadowOf(Looper.getMainLooper()).idle()
        val recyclerView = dialog.requireDialog().findViewById<RecyclerView>(R.id.previewList)
        layoutRecyclerView(dialog)
        shadowOf(Looper.getMainLooper()).idle()
        return (0 until requireNotNull(recyclerView.adapter).itemCount).map { position ->
            val holder = requireNotNull(recyclerView.findViewHolderForAdapterPosition(position))
            holder.itemView.findViewById<TextView>(viewId).text.toString()
        }
    }

    private fun layoutRecyclerView(dialog: BatchRenameDialogFragment) {
        val recyclerView = dialog.requireDialog().findViewById<RecyclerView>(R.id.previewList)
        val width = dialog.resources.displayMetrics.widthPixels
        val height = (260 * dialog.resources.displayMetrics.density).toInt()
        recyclerView.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        recyclerView.layout(0, 0, width, height)
    }

    private fun isApplyEnabled(dialog: BatchRenameDialogFragment): Boolean =
        (dialog.requireDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).isEnabled

    private fun file(name: String, isDirectory: Boolean = false) = FileItem(
        LinuxFileSystemProvider.getPath(URI.create("file:///tmp/$name")),
        Collator.getInstance().getCollationKeyForFileName(name),
        mock(java8.nio.file.attribute.BasicFileAttributes::class.java).apply {
            doReturn(isDirectory).`when`(this).isDirectory
        },
        null, null, false, if (isDirectory) MimeType.DIRECTORY else MimeType.TEXT_PLAIN
    )

    companion object {
        private const val DIALOG_TAG = "batch-rename"
    }
}
