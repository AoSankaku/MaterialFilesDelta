/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import java.text.Collator
import java.util.Locale
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.attribute.FileTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.app.defaultSharedPreferences
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class FileSortPrioritySymbolsTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
        setSymbols("")
    }

    @After
    fun tearDown() {
        defaultSharedPreferences.edit().remove(PREFERENCE_KEY).commit()
    }

    @Test
    fun selectedPrefixComesFirstInAscendingNameOrder() {
        setSymbols(".")
        assertEquals(
            listOf(".zulu", "alpha"),
            names(listOf(file("alpha"), file(".zulu")), nameOptions())
        )
    }

    @Test
    fun selectedPrefixAlsoComesFirstInDescendingNameOrder() {
        setSymbols("!")
        assertEquals(
            listOf("!alpha", "zulu"),
            names(listOf(file("zulu"), file("!alpha")), nameOptions(descending = true))
        )
    }

    @Test
    fun symbolsMatchOnlyTheFirstCharacter() {
        setSymbols("!")
        assertEquals(
            listOf("!zulu", "alpha!middle", "beta"),
            names(listOf(file("alpha!middle"), file("beta"), file("!zulu")), nameOptions())
        )
    }

    @Test
    fun supplementarySymbolsDoNotMatchAnotherEmojiSharingTheirSurrogate() {
        setSymbols(" 🚀 🚀 ")
        val comparator = nameOptions().createComparator()
        assertTrue(comparator.compare(file("🚀zulu"), file("😀alpha")) < 0)
        assertTrue(comparator.compare(file("🚀zulu"), file(" alpha")) < 0)
    }

    @Test
    fun changingThePreferenceUsesANewSnapshotWithoutChangingAnExistingComparator() {
        val files = listOf(file("_alpha"), file(".zulu"), file("beta"))
        setSymbols(".")
        val comparator = nameOptions().createComparator()
        setSymbols("_")
        assertEquals(".zulu", files.sortedWith(comparator).first().name)
        assertEquals("_alpha", files.sortedWith(nameOptions().createComparator()).first().name)
    }

    @Test
    fun clearingSymbolsRestoresTheExistingNameOrder() {
        val files = listOf(file("alpha"), file(".zulu"))
        setSymbols(".")
        assertEquals(".zulu", names(files, nameOptions()).first())
        setSymbols("")
        assertEquals(listOf("alpha", ".zulu"), names(files, nameOptions()))
        setSymbols(" \t\n")
        assertEquals(listOf("alpha", ".zulu"), names(files, nameOptions()))
    }

    @Test
    fun priorityKeepsDirectoriesFirstAndSortsInsideEachGroup() {
        setSymbols("_")
        val files = listOf(
            file("b"), file("_file"), file("aFolder", directory = true),
            file("_zFolder", directory = true)
        )
        assertEquals(
            listOf("_zFolder", "aFolder", "_file", "b"),
            names(files, nameOptions().copy(isDirectoriesFirst = true))
        )
    }

    @Test
    fun priorityDoesNotOverrideOtherSortKeysOrTheirNameTieBreaks() {
        setSymbols(".")
        val files = listOf(file(".zulu.txt", size = 100), file("alpha.bin", size = 1))
        for (by in listOf(FileSortOptions.By.SIZE, FileSortOptions.By.LAST_MODIFIED,
                FileSortOptions.By.TYPE)) {
            assertEquals(
                listOf("alpha.bin", ".zulu.txt"),
                names(files, FileSortOptions(by, FileSortOptions.Order.ASCENDING, false))
            )
        }
        assertEquals(
            listOf("alpha", ".zulu"),
            names(
                listOf(file(".zulu"), file("alpha")),
                FileSortOptions(FileSortOptions.By.SIZE, FileSortOptions.Order.ASCENDING, false)
            )
        )
    }

    @Test
    fun refreshingSortAppliesEditedSymbolsToAlreadyLoadedRows() = runBlocking {
        val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
        val adapter = FileListAdapter(mock(FileListAdapter.Listener::class.java), scope)
        try {
            adapter.sortOptions = nameOptions()
            val files = listOf(file(".zulu"), file("alpha"))
            adapter.replaceListAndIsSearching(
                files, isSearching = false, showHiddenFiles = true
            ).join()
            assertEquals(listOf("alpha", ".zulu"), adapter.list.map { it.name })

            setSymbols(".")
            adapter.refreshSort().join()
            assertEquals(listOf(".zulu", "alpha"), adapter.list.map { it.name })
        } finally {
            adapter.clear()
            scope.cancel()
        }
    }

    private fun setSymbols(symbols: String) {
        defaultSharedPreferences.edit().putString(PREFERENCE_KEY, symbols).commit()
    }

    private fun nameOptions(descending: Boolean = false) = FileSortOptions(
        FileSortOptions.By.NAME,
        if (descending) FileSortOptions.Order.DESCENDING else FileSortOptions.Order.ASCENDING,
        false
    )

    private fun names(files: List<FileItem>, options: FileSortOptions): List<String> =
        files.sortedWith(options.createComparator()).map { it.name }

    private fun file(name: String, directory: Boolean = false, size: Long = 1): FileItem {
        val attributes = mock(BasicFileAttributes::class.java)
        `when`(attributes.isDirectory).thenReturn(directory)
        `when`(attributes.size()).thenReturn(size)
        `when`(attributes.lastModifiedTime()).thenReturn(FileTime.fromMillis(size))
        return FileItem(
            LinuxFileSystemProvider.fileSystem.getPath("/$name"),
            Collator.getInstance(Locale.ENGLISH).getCollationKeyForFileName(name), attributes,
            null, null, false, if (directory) MimeType.DIRECTORY else MimeType.TEXT_PLAIN
        )
    }

    private companion object {
        const val PREFERENCE_KEY = "key_file_list_name_priority_symbols"
    }
}
