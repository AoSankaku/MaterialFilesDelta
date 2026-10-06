/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.widget.FrameLayout
import androidx.appcompat.view.ContextThemeWrapper
import java.text.Collator
import java8.nio.file.FileSystem
import java8.nio.file.Path
import java8.nio.file.spi.FileSystemProvider
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.attribute.FileTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.R
import me.zhanghai.android.files.cryptomator.CryptomatorCreateActivity
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.valueCompat
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.mockito.Mockito.verifyNoInteractions
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class FileListAdapterEncryptEligibilityTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test
    fun bindingUsesCachedEligibilityWithoutReadingPathProvider() = runBlocking {
        val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
        val adapter = FileListAdapter(mock(FileListAdapter.Listener::class.java), scope).apply {
            viewType = FileViewType.LIST
            sortOptions = FileSortOptions(
                FileSortOptions.By.NAME, FileSortOptions.Order.ASCENDING, true
            )
            nameEllipsize = Settings.FILE_NAME_ELLIPSIZE.valueCompat
        }
        val first = file("cached-false", canEncrypt = false)
        val second = file("cached-true", canEncrypt = true)
        try {
            adapter.replaceListAndIsSearching(listOf(first.item, second.item), isSearching = true)
                .join()
            val themedContext = ContextThemeWrapper(
                RuntimeEnvironment.getApplication(), R.style.Theme_MaterialFiles
            )
            val parent = FrameLayout(themedContext)

            for (index in 0..1) {
                val holder = adapter.onCreateViewHolder(parent, FileViewType.LIST.ordinal)
                adapter.onBindViewHolder(holder, index, emptyList())
                assertEquals(
                    index == 1,
                    holder.popupMenu.menu.findItem(R.id.action_encrypt_folder).isVisible
                )
            }

            verifyNoInteractions(first.provider, second.provider)
        } finally {
            adapter.clear()
            scope.cancel()
        }
    }

    @Test
    fun unsupportedNormalizedPathIsRejectedBeforeProviderReads() {
        val path = mock(Path::class.java)
        val fileSystem = mock(FileSystem::class.java)
        val provider = mock(FileSystemProvider::class.java)
        `when`(path.toAbsolutePath()).thenReturn(path)
        `when`(path.normalize()).thenReturn(path)
        `when`(path.toString()).thenReturn("/tmp/not-supported")
        `when`(path.fileSystem).thenReturn(fileSystem)
        `when`(fileSystem.provider()).thenReturn(provider)

        assertFalse(CryptomatorCreateActivity.isSupported(path))

        verifyNoInteractions(provider)
    }

    private fun file(name: String, canEncrypt: Boolean): FileAndProvider {
        val path = mock(Path::class.java)
        val fileName = mock(Path::class.java)
        val fileSystem = mock(FileSystem::class.java)
        val provider = mock(FileSystemProvider::class.java)
        val parent = mock(Path::class.java)
        val attributes = mock(BasicFileAttributes::class.java)
        `when`(path.toString()).thenReturn("/storage/emulated/0/$name")
        `when`(path.toAbsolutePath()).thenReturn(path)
        `when`(path.normalize()).thenReturn(path)
        `when`(path.parent).thenReturn(parent)
        `when`(path.fileName).thenReturn(fileName)
        `when`(fileName.toString()).thenReturn(name)
        `when`(path.fileSystem).thenReturn(fileSystem)
        `when`(fileSystem.isReadOnly).thenReturn(false)
        `when`(fileSystem.provider()).thenReturn(provider)
        `when`(attributes.isDirectory).thenReturn(true)
        `when`(attributes.isSymbolicLink).thenReturn(false)
        `when`(attributes.lastModifiedTime()).thenReturn(FileTime.fromMillis(0))
        val item = FileItem(
            path, Collator.getInstance().getCollationKey(name), attributes, null, null,
            false, MimeType.DIRECTORY, canEncrypt = canEncrypt
        )
        return FileAndProvider(item, provider)
    }

    private data class FileAndProvider(val item: FileItem, val provider: FileSystemProvider)
}
