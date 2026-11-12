package me.zhanghai.android.files.filelist

import android.app.Application
import android.os.Bundle
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStoreOwner
import java.text.Collator
import java8.nio.file.Path
import java8.nio.file.Paths
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.provider.archive.archiveFile
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import me.zhanghai.android.files.provider.archive.replaceArchiveSource
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ArchiveDownloadNavigationTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test
    fun remappingKeepsCurrentFolderAndBothDirectionsOfHistoryWithIndependentScrollStates() {
        val source = Paths.get("/downloads/book.zip.crdownload")
        val completed = Paths.get("/downloads/book.zip")
        val root = source.createArchiveRootPath()
        val chapter = root.resolve("chapter")
        val deeper = chapter.resolve("pictures")
        val chapterScroll = Bundle().apply { putInt("row", 17) }
        val deeperScroll = Bundle().apply { putInt("row", 29) }
        val original = TrailData.of(chapter).navigateTo(chapterScroll, deeper)
            .navigateTo(deeperScroll, chapter)
        val replacement = original.replaceArchiveSource(source, completed, chapterScroll)

        assertEquals(original.currentIndex, replacement.currentIndex)
        assertEquals(completed.createArchiveRootPath().resolve("chapter"), replacement.currentPath)
        assertSame(chapterScroll, replacement.pendingState)
        val forward = replacement.navigateTo(chapterScroll,
            completed.createArchiveRootPath().resolve("chapter/pictures"))
        assertSame(deeperScroll, forward.pendingState)
        assertEquals(completed.createArchiveRootPath(), replacement.navigateUp()!!.currentPath)
        assertSame(deeperScroll, original.navigateTo(chapterScroll, deeper).pendingState)
    }

    @Test
    fun remappingReachesNestedArchivesAndLeavesUnrelatedFilesUnchanged() {
        val source = Paths.get("/downloads/book.zip.part")
        val completed = Paths.get("/downloads/book.zip")
        val inner = source.createArchiveRootPath().resolve("folder/inner.zip").createArchiveRootPath()
        val expectedInner = completed.createArchiveRootPath().resolve("folder/inner.zip")
            .createArchiveRootPath()
        assertEquals(expectedInner.resolve("images/photo.jpg"),
            inner.resolve("images/photo.jpg").replaceArchiveSource(source, completed))
        assertEquals(completed, inner.replaceArchiveSource(source, completed).archiveFile.archiveFile)
        val unrelated = Paths.get("/downloads/other.zip").createArchiveRootPath().resolve("folder")
        assertSame(unrelated, unrelated.replaceArchiveSource(source, completed))
    }

    @Test
    fun switchingPreservesSelectionSearchAndScrollWithoutJumpingToArchiveRoot() {
        withViewModel { model ->
            val source = Paths.get("/downloads/book.zip.part")
            val completed = Paths.get("/downloads/book.zip")
            val folder = source.createArchiveRootPath().resolve("chapter")
            val selected = fileItem(folder.resolve("photo.jpg"))
            val unrelated = fileItem(Paths.get("/downloads/keep.txt"))
            model.resetTo(folder)
            model.search("photo")
            model.replaceSelectedFiles(fileItemSetOf(selected, unrelated))
            val scroll = Bundle().apply { putInt("row", 17) }

            assertTrue(model.switchToCompletedArchive(source, completed, scroll))

            val newFolder = completed.createArchiveRootPath().resolve("chapter")
            assertEquals(newFolder, model.currentPath)
            assertEquals(setOf(newFolder.resolve("photo.jpg"), unrelated.path),
                model.selectedFiles.map { it.path }.toSet())
            assertTrue(model.searchState.isSearching)
            assertEquals("photo", model.searchState.query)
            assertEquals(17, (model.pendingState as Bundle).getInt("row"))
            assertNull(model.pendingState)
        }
    }

    @Test
    fun staleOrUnrelatedCompletionCannotChangeTheCurrentPane() {
        withViewModel { model ->
            val source = Paths.get("/downloads/book.zip.part")
            val other = Paths.get("/downloads/other")
            model.resetTo(other)
            assertFalse(model.switchToCompletedArchive(source, Paths.get("/downloads/book.zip"), null))
            assertEquals(other, model.currentPath)
            val folder = source.createArchiveRootPath().resolve("chapter")
            model.resetTo(folder)
            assertFalse(model.switchToCompletedArchive(source, Paths.get("/elsewhere/book.zip"), null))
            assertEquals(folder, model.currentPath)
        }
    }

    @Test
    fun browserZipNamesAreListableWithoutDeclaringOtherPartialDownloadsAsArchives() {
        for (name in listOf("book.zip.crdownload", "book.zip.part", "book.aB12_cd-.zip.part")) {
            assertTrue(name, Paths.get("/downloads/$name").isArchiveFile(MimeType.GENERIC))
            assertFalse(name, Paths.get("/downloads/$name").isArchiveFile(MimeType.DIRECTORY))
        }
        for (name in listOf("movie.mp4.part", "notes.txt.crdownload", "book.zip.part.bak")) {
            assertFalse(name, Paths.get("/downloads/$name").isArchiveFile(MimeType.GENERIC))
        }
    }

    private fun withViewModel(block: (FileListViewModel) -> Unit) {
        val store = ViewModelStore()
        val owner = object : ViewModelStoreOwner { override val viewModelStore = store }
        val model = ViewModelProvider(owner)[FileListViewModel::class.java]
        val observer = Observer<Path> { }
        model.currentPathLiveData.observeForever(observer)
        try {
            block(model)
        } finally {
            model.currentPathLiveData.removeObserver(observer)
            store.clear()
        }
    }

    private fun fileItem(path: Path) = FileItem(path,
        Collator.getInstance().getCollationKey(path.fileName.toString()),
        mock(BasicFileAttributes::class.java), null, null, false, MimeType.GENERIC)
}
