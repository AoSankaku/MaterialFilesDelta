/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.Spinner
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import java.text.Collator
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.provider.document.DocumentFileSystem
import me.zhanghai.android.files.provider.document.DocumentFileSystemProvider
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.libarchive.Archive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class CreateArchiveDialogFragmentTest {
    class Host : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(intent.getIntExtra("theme", R.style.Theme_MaterialFiles))
            super.onCreate(savedInstanceState)
        }
    }

    class ArchiveHostFragment : Fragment(), CreateArchiveDialogFragment.Listener {
        var request: ArchiveRequest? = null
        override fun hasFileWithName(name: String) = false
        override fun archive(
            files: FileItemSet, name: String, format: Int, filter: Int, password: String?,
            compressionLevel: Int
        ) {
            request = ArchiveRequest(name, format, filter, password, compressionLevel)
        }
    }

    data class ArchiveRequest(
        val name: String, val format: Int, val filter: Int, val password: String?, val level: Int
    )

    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        val application = RuntimeEnvironment.getApplication()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, application)
        Settings.CREATE_ARCHIVE_TYPE.putValue(R.id.zipRadio)
    }

    @Test
    fun sdCardFolderOpensCompressionDialogWithoutQueryingDocumentsProvider() {
        for (theme in listOf(R.style.Theme_MaterialFiles, R.style.Theme_MaterialFiles_Material3)) {
            Robolectric.buildActivity(Host::class.java, Intent().putExtra("theme", theme))
                .setup().use { controller ->
                val host = controller.get()
                val parent = ArchiveHostFragment()
                host.supportFragmentManager.beginTransaction().add(parent, "archive-host").commitNow()
                val fileSystem = DocumentFileSystem(
                    DocumentFileSystemProvider,
                    Uri.parse("content://com.android.externalstorage.documents/tree/1234-5678%3A")
                )
                val path = fileSystem.getPath("/Photos")
                val file = FileItem(
                    path, Collator.getInstance().getCollationKeyForFileName("Photos"),
                    mock(BasicFileAttributes::class.java), null, null, false, MimeType.DIRECTORY
                )
                CreateArchiveDialogFragment.show(fileItemSetOf(file), parent)
                parent.childFragmentManager.executePendingTransactions()
                val dialog = parent.childFragmentManager.fragments.single()
                    as CreateArchiveDialogFragment
                assertEquals("Photos", dialog.requireDialog().findViewById<EditText>(R.id.nameEdit)
                    .text.toString())
                assertEquals(R.id.zipRadio, dialog.requireDialog()
                    .findViewById<RadioGroup>(R.id.typeGroup).checkedRadioButtonId)
                val decor = dialog.requireDialog().window!!.decorView
                val density = host.resources.displayMetrics.density
                repeat(3) {
                    decor.measure(
                        View.MeasureSpec.makeMeasureSpec((320 * density).toInt(), View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec((480 * density).toInt(), View.MeasureSpec.AT_MOST)
                    )
                    decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
                    assertFalse(decor.viewTreeObserver.dispatchOnPreDraw())
                }
            }
        }
    }

    @Test
    fun encryptedSevenZDispatchesChosenCompressionLevelAndDoesNotSavePassword() {
        withDialog { dialog, parent ->
            val window = dialog.requireDialog()
            window.findViewById<RadioGroup>(R.id.typeGroup).check(R.id.sevenZRadio)
            val password = window.findViewById<EditText>(R.id.passwordEdit)
            assertTrue(password.parent is android.view.View)
            assertFalse(password.isSaveEnabled)
            password.setText("  パスワード  ")
            window.findViewById<Spinner>(R.id.compressionLevelSpinner).setSelection(9)
            (window as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            assertEquals(
                ArchiveRequest("Photos.7z", Archive.FORMAT_7ZIP, Archive.FILTER_NONE,
                    "  パスワード  ", 9), parent.request
            )
        }
    }

    @Test
    fun tarXzDoesNotUseHiddenPasswordAndUsesDefaultLevel() {
        withDialog { dialog, parent ->
            val window = dialog.requireDialog()
            window.findViewById<EditText>(R.id.passwordEdit).setText("unused")
            window.findViewById<RadioGroup>(R.id.typeGroup).check(R.id.tarXzRadio)
            assertEquals(View.GONE, window.findViewById<View>(R.id.passwordLayout).visibility)
            (window as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            assertEquals(
                ArchiveRequest("Photos.tar.xz", Archive.FORMAT_TAR, Archive.FILTER_XZ, null, 6),
                parent.request
            )
        }
    }

    @Test
    fun unrelatedSavedResourceIdFallsBackToZip() {
        Settings.CREATE_ARCHIVE_TYPE.putValue(R.id.nameEdit)
        withDialog { dialog, _ ->
            assertEquals(R.id.zipRadio, dialog.requireDialog()
                .findViewById<RadioGroup>(R.id.typeGroup).checkedRadioButtonId)
        }
    }

    private fun withDialog(block: (CreateArchiveDialogFragment, ArchiveHostFragment) -> Unit) {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val parent = ArchiveHostFragment()
            host.supportFragmentManager.beginTransaction().add(parent, "archive-host").commitNow()
            val fileSystem = DocumentFileSystem(DocumentFileSystemProvider,
                Uri.parse("content://com.android.externalstorage.documents/tree/1234-5678%3A"))
            val file = FileItem(
                fileSystem.getPath("/Photos"),
                Collator.getInstance().getCollationKeyForFileName("Photos"),
                mock(BasicFileAttributes::class.java), null, null, false, MimeType.DIRECTORY
            )
            CreateArchiveDialogFragment.show(fileItemSetOf(file), parent)
            parent.childFragmentManager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()
            block(parent.childFragmentManager.fragments.single() as CreateArchiveDialogFragment, parent)
        }
    }
}
