package me.zhanghai.android.files.filelist

import android.app.Application
import android.os.Bundle
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.ViewModel
import java.text.Collator
import java8.nio.file.Path
import java8.nio.file.Paths
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.provider.archive.archiveFile
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import me.zhanghai.android.files.provider.archive.ArchiveNameEncodingPolicy
import me.zhanghai.android.files.provider.archive.archiveApplyNameEncoding
import me.zhanghai.android.files.provider.archive.ArchiveNameEncodingRequiredException
import me.zhanghai.android.files.provider.archive.archiver.ArchiveNameEncodingSuggestion
import me.zhanghai.android.files.util.CloseableLiveData
import me.zhanghai.android.files.util.Stateful
import me.zhanghai.android.files.util.Loading
import me.zhanghai.android.files.util.Success
import me.zhanghai.android.files.provider.archive.replaceArchiveSource
import me.zhanghai.android.files.provider.archive.DownloadedZipHandoff
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.FileSystemRoot
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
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
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
            "me.zhanghai.android.files.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        )
        Settings.STORAGES.putValue(listOf(FileSystemRoot(null, true)))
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
    fun switchingInvalidatesThePreviousDownloadsCachedDirectoryIndex() {
        withViewModel { model ->
            val source = Paths.get("/downloads/cache-check.zip.part")
            val completed = Paths.get("/downloads/cache-check.zip")
            val root = completed.createArchiveRootPath()
            FileListCache.put(root, listOf(fileItem(root.resolve("old-download.txt"))),
                FileListCache.revision(root))
            assertNotNull(FileListCache.get(root))
            model.resetTo(source.createArchiveRootPath().resolve("chapter"))

            assertTrue(model.switchToCompletedArchive(source, completed, null))

            assertNull(FileListCache.get(root))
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

    @Test
    fun aNewDownloadAtTheSameTemporaryPathReplacesTheOlderIdentity() {
        val source = Paths.get("/downloads/reused.zip.part")
        val completed = Paths.get("/downloads/reused.zip")
        val firstDownload = mock(DownloadedZipHandoff::class.java)
        val secondDownload = mock(DownloadedZipHandoff::class.java)
        `when`(firstDownload.completedPath()).thenReturn(null)
        `when`(secondDownload.completedPath()).thenReturn(completed)
        var captures = 0
        withViewModel(factory = { FileListViewModel {
            if (++captures == 1) firstDownload else secondDownload
        } }) { model ->
            assertNull(model.findCompletedDownloadedArchive(source))
            assertEquals(completed, model.findCompletedDownloadedArchive(source))
        }
    }

    @Test
    fun completionIsRevalidatedAfterPreparationUsingTheSameCapturedDownload() {
        val source = Paths.get("/downloads/race.zip.part")
        val completed = Paths.get("/downloads/race.zip")
        val handoff = mock(DownloadedZipHandoff::class.java)
        `when`(handoff.completedPath()).thenReturn(completed, null)
        var captures = 0
        withViewModel(factory = { FileListViewModel { ++captures; handoff } }) { model ->
            assertEquals(completed, model.findCompletedDownloadedArchive(source))
            val paths = listOf(source.createArchiveRootPath().resolve("chapter"))

            assertNull(model.prepareCompletedDownloadedArchive(source, completed, paths))
            assertEquals("Preparation must recheck the original download, not recapture it", 1, captures)
        }
    }

    private fun withViewModel(
        factory: () -> FileListViewModel = { FileListViewModel() },
        block: (FileListViewModel) -> Unit
    ) {
        val store = ViewModelStore()
        val owner = object : ViewModelStoreOwner { override val viewModelStore = store }
        val providerFactory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = factory() as T
        }
        val model = ViewModelProvider(owner, providerFactory)[FileListViewModel::class.java]
        val observer = Observer<Path> { }
        model.currentPathLiveData.observeForever(observer)
        try {
            block(model)
        } finally {
            model.currentPathLiveData.removeObserver(observer)
            store.clear()
        }
    }

    @Test
    fun encodingChangesClearOnlyAffectedEntriesAndDiscardStaleNestedNavigation() {
        withViewModel { model ->
            val root = Paths.get("/downloads/names.zip").createArchiveRootPath()
            val nested = root.resolve("folder/inner.zip").createArchiveRootPath().resolve("old-folder")
            val stale = fileItem(nested.resolve("photo.jpg"))
            val unrelated = fileItem(Paths.get("/downloads/keep.txt"))
            model.resetTo(nested)
            model.search("photo")
            model.replaceSelectedFiles(fileItemSetOf(stale, unrelated))
            model.addToPasteState(true, fileItemSetOf(stale, unrelated))
            model.archiveDownloadScrollAnchor = ArchiveDownloadScrollAnchor(nested, stale.path, 13)
            root.archiveApplyNameEncoding(ArchiveNameEncodingPolicy.explicit("windows-31j"))

            assertTrue(model.onArchiveNameEncodingChanged(root))

            assertEquals(root, model.currentPath)
            assertFalse(model.searchState.isSearching)
            assertEquals(setOf(unrelated.path), model.selectedFiles.map { it.path }.toSet())
            assertEquals(setOf(unrelated.path), model.pasteState.files.map { it.path }.toSet())
            assertNull(model.archiveDownloadScrollAnchor)
            assertFalse(model.saveState(null).trailData.trail.contains(nested))
            model.clearPasteState()
        }
    }

    @Test
    fun encodingChangesLeaveAnUnrelatedPaneAtItsCurrentLocation() {
        withViewModel { model ->
            val root = Paths.get("/downloads/names-other.zip").createArchiveRootPath()
            val folder = Paths.get("/downloads/unrelated")
            model.resetTo(folder)
            assertFalse(model.onArchiveNameEncodingChanged(root))
            assertEquals(folder, model.currentPath)
        }
    }

    @Test
    fun keepingTheSameNamesPreservesTheFolderSearchSelectionAndScroll() {
        withViewModel { model ->
            val root = Paths.get("/downloads/keep-names.zip").createArchiveRootPath()
            val folder = root.resolve("chapter")
            val selected = fileItem(folder.resolve("photo.jpg"))
            model.resetTo(folder)
            model.rememberArchiveNameEncoding(folder)
            model.search("photo")
            model.replaceSelectedFiles(fileItemSetOf(selected))
            val scroll = Bundle().apply { putInt("row", 23) }
            model.saveScrollState(scroll)
            root.archiveApplyNameEncoding(ArchiveNameEncodingPolicy.APP_DEFAULT)

            assertTrue(model.onArchiveNameEncodingChanged(root))

            assertEquals(folder, model.currentPath)
            assertTrue(model.searchState.isSearching)
            assertEquals(setOf(selected.path), model.selectedFiles.map { it.path }.toSet())
            assertEquals(23, (model.pendingState as Bundle).getInt("row"))
        }
    }

    @Test
    fun unchangedNamesKeepCommittedRowsDuringAnActiveSourceRestart() {
        val sources = mutableListOf<TestArchiveSource>()
        withViewModel(factory = { FileListViewModel(createListSource = {
            TestArchiveSource().also { sources.add(it) }
        }) }) { model ->
            val root = Paths.get("/downloads/active-rows.zip").createArchiveRootPath()
            val folder = root.resolve("chapter")
            model.resetTo(folder)
            model.rememberArchiveNameEncoding(folder)
            val observer = Observer<Stateful<List<FileItem>>> {}
            model.fileListLiveData.observeForever(observer)
            try {
                val rows = List(40) { fileItem(folder.resolve("$it.jpg")) }
                sources.last().publish(rows)
                root.archiveApplyNameEncoding(ArchiveNameEncodingPolicy.APP_DEFAULT)

                model.onArchiveNameEncodingChanged(root)

                assertEquals(folder, model.currentPath)
                assertTrue(model.fileListStateful is Loading)
                assertEquals(rows.map { it.path }, model.fileListStateful.value!!.map { it.path })
            } finally {
                model.fileListLiveData.removeObserver(observer)
            }
        }
    }

    @Test
    fun cancelledConfirmationSurvivesNewFailureObjectsUntilRetryNavigationOrNewRevision() {
        withViewModel { model ->
            val root = Paths.get("/downloads/cancelled-view.zip").createArchiveRootPath()
            val suggestion = ArchiveNameEncodingSuggestion("windows-31j", "�.jpg", "写真.jpg")
            model.resetTo(root)
            val first = ArchiveNameEncodingRequiredException(root, suggestion)
            model.cancelArchiveNameEncoding(first)
            assertTrue(model.isArchiveNameEncodingCancelled(ArchiveNameEncodingRequiredException(root, suggestion)))
            model.clearArchiveNameEncodingCancellation()
            assertFalse(model.isArchiveNameEncodingCancelled(first))
            model.cancelArchiveNameEncoding(first)
            root.archiveApplyNameEncoding(ArchiveNameEncodingPolicy.explicit("UTF-8"))
            assertFalse(model.isArchiveNameEncodingCancelled(first))
            val newer = ArchiveNameEncodingRequiredException(root, suggestion)
            model.cancelArchiveNameEncoding(newer)
            model.resetTo(Paths.get("/downloads/elsewhere"))
            assertFalse(model.isArchiveNameEncodingCancelled(newer))
        }
    }

    @Test
    fun completionNoticeIsOneShotAndCannotAppearAfterUnrelatedNavigation() {
        withViewModel { model ->
            val source = Paths.get("/downloads/notice.zip.part")
            val completed = Paths.get("/downloads/notice.zip")
            model.resetTo(source.createArchiveRootPath())
            assertTrue(model.switchToCompletedArchive(source, completed, null))
            assertTrue(model.isCompletedArchiveVisible)
            assertTrue(model.consumeArchiveDownloadNotice(model.currentPath))
            assertFalse(model.consumeArchiveDownloadNotice(model.currentPath))
            model.resetTo(source.createArchiveRootPath())
            assertTrue(model.switchToCompletedArchive(source, completed, null))
            model.resetTo(Paths.get("/downloads/elsewhere"))
            assertFalse(model.consumeArchiveDownloadNotice(model.currentPath))
            assertFalse(model.isCompletedArchiveVisible)
        }
    }

    private fun fileItem(path: Path) = FileItem(path,
        Collator.getInstance().getCollationKey(path.fileName.toString()),
        mock(BasicFileAttributes::class.java), null, null, false, MimeType.GENERIC)

    private class TestArchiveSource : CloseableLiveData<Stateful<List<FileItem>>>(Loading(null)) {
        fun publish(rows: List<FileItem>) { value = Success(rows) }
        override fun close() {}
    }
}
