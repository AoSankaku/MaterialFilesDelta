package me.zhanghai.android.files.filelist

import android.app.Application
import android.os.Bundle
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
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
                dialog.findViewById<android.widget.TextView>(android.R.id.message)!!.text.toString())
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(files, parent.deleted)
            assertEquals(fileItemSetOf(local), parent.trashed)
        }
    }

    @Test fun permanentDeletionNeedsItsOwnExplicitConfirmation() {
        val files = fileItemSetOf(file("photo.jpg"))
        withDialog(files, files) { parent, dialog ->
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(parent.deleted)
            parent.childFragmentManager.executePendingTransactions()
            val permanent = parent.childFragmentManager.fragments
                .filterIsInstance<ConfirmDeleteFilesDialogFragment>().last()
                .requireDialog() as AlertDialog
            assertEquals(parent.getString(R.string.trash_delete_permanently),
                permanent.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
            permanent.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(files, parent.deleted)
            assertTrue(parent.trashed!!.isEmpty())
        }
    }

    @Test fun cancelDoesNotStartDeletion() {
        val files = fileItemSetOf(file("document.txt"))
        withDialog(files, files) { parent, dialog ->
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(parent.deleted)
            assertNull(parent.trashed)
        }
    }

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
