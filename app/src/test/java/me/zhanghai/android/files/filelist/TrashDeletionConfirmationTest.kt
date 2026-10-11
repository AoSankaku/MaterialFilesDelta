package me.zhanghai.android.files.filelist

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import java.net.URI
import java.text.Collator
import java8.nio.file.attribute.FileTime
import me.zhanghai.android.files.R
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.provider.common.PosixFileType
import me.zhanghai.android.files.provider.linux.LinuxFileAttributes
import me.zhanghai.android.files.provider.linux.LinuxFileKey
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider
import me.zhanghai.android.files.util.putArgs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class TrashDeletionConfirmationTest {
    class Host : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(com.google.android.material.R.style.Theme_MaterialComponents_DayNight_NoActionBar)
            super.onCreate(savedInstanceState)
        }
    }

    class Parent : Fragment(), ConfirmDeleteFilesDialogFragment.Listener {
        var deleted: FileItemSet? = null
        var trashed: FileItemSet? = null
        override fun deleteFiles(files: FileItemSet, trashFiles: FileItemSet) {
            deleted = files
            trashed = trashFiles
        }
    }

    @Test fun trashDecisionStaysFixedUntilConfirmationEvenIfStorageChanges() {
        val local = file("local.txt")
        val unsupported = file("unsupported.txt")
        val files = fileItemSetOf(local, unsupported)
        withDialog(files, fileItemSetOf(local)) { parent, dialog ->
            assertEquals(parent.getString(R.string.trash_mixed_message_format, 1, 1),
                dialog.findViewById<android.widget.TextView>(R.id.deleteMessage)!!.text.toString())
            assertEquals(View.VISIBLE, dialog.findViewById<View>(R.id.deleteMessage)!!.visibility)
            dialog.button(R.id.confirmButton).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(files, parent.deleted)
            assertEquals(fileItemSetOf(local), parent.trashed)
        }
    }

    @Test fun permanentDeletionNeedsItsOwnExplicitConfirmation() {
        val files = fileItemSetOf(file("photo.jpg"))
        withDialog(files, files) { parent, dialog ->
            dialog.button(R.id.permanentButton).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(parent.deleted)
            parent.childFragmentManager.executePendingTransactions()
            val permanent = parent.childFragmentManager.fragments
                .filterIsInstance<ConfirmDeleteFilesDialogFragment>().last()
                .requireDialog() as AlertDialog
            assertEquals(parent.getString(R.string.trash_delete_permanently),
                permanent.button(R.id.confirmButton).text.toString())
            assertEquals(View.GONE, permanent.button(R.id.permanentButton).visibility)
            assertNotNull(permanent.button(R.id.confirmButton).icon)
            permanent.button(R.id.confirmButton).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(files, parent.deleted)
            assertTrue(parent.trashed!!.isEmpty())
        }
    }

    @Test fun cancelDoesNotStartDeletion() {
        val files = fileItemSetOf(file("document.txt"))
        withDialog(files, files) { parent, dialog ->
            dialog.button(R.id.cancelButton).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(parent.deleted)
            assertNull(parent.trashed)
        }
    }

    @Test
    @Config(qualifiers = "en-w320dp-h640dp", fontScale = 1.5f)
    fun buttonsHaveIconsAndKeepRequestedOrderOnNarrowScreens() {
        assertButtonOrderAndIcons()
    }

    @Test
    @Config(qualifiers = "ja-w720dp-h600dp-night")
    fun buttonsKeepRequestedOrderOnWideScreensInJapanese() {
        assertButtonOrderAndIcons()
    }

    private fun assertButtonOrderAndIcons() {
        val files = fileItemSetOf(file("document.txt"))
        withDialog(files, files) { parent, dialog ->
            val decor = dialog.window!!.decorView
            val metrics = parent.resources.displayMetrics
            decor.measure(View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.AT_MOST))
            decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
            val move = dialog.button(R.id.confirmButton)
            val permanent = dialog.button(R.id.permanentButton)
            val cancel = dialog.button(R.id.cancelButton)
            assertEquals(parent.getString(R.string.trash_move), move.text.toString())
            assertEquals(parent.getString(R.string.trash_delete_permanently), permanent.text.toString())
            assertEquals(parent.getString(android.R.string.cancel), cancel.text.toString())
            assertTrue(move.bottom <= permanent.top)
            assertTrue(permanent.bottom <= cancel.top)
            for (button in listOf(move, permanent, cancel)) {
                assertEquals(View.VISIBLE, button.visibility)
                assertTrue(button.height >= parent.resources.getDimensionPixelSize(R.dimen.touch_target_size))
                assertNotNull(button.icon)
                for (line in 0 until button.layout.lineCount) {
                    assertEquals(0, button.layout.getEllipsisCount(line))
                }
            }
        }
    }

    private fun AlertDialog.button(id: Int): MaterialButton = findViewById<MaterialButton>(id)!!

    private fun withDialog(files: FileItemSet, trashFiles: FileItemSet,
        action: (Parent, AlertDialog) -> Unit) {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val parent = Parent()
            controller.get().supportFragmentManager.beginTransaction().add(parent, "parent").commitNow()
            val fragment = ConfirmDeleteFilesDialogFragment()
                .putArgs(ConfirmDeleteFilesDialogFragment.Args(files, trashFiles))
            fragment.showNow(parent.childFragmentManager, "delete")
            action(parent, fragment.requireDialog() as AlertDialog)
        }
    }

    private fun file(name: String): FileItem {
        val path = LinuxFileSystemProvider.getPath(URI.create("file:///storage/emulated/0/$name"))
        val time = FileTime.fromMillis(1000)
        val attributes = LinuxFileAttributes(time, time, time, PosixFileType.REGULAR_FILE, 10,
            LinuxFileKey(1, name.hashCode().toLong()), null, null, null, null)
        return FileItem(path, Collator.getInstance().getCollationKeyForFileName(name), attributes,
            null, null, false, MimeType.TEXT_PLAIN)
    }
}
