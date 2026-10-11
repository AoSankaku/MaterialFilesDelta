/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import java.io.IOException
import java.io.InterruptedIOException
import java8.nio.file.DirectoryStream
import java8.nio.file.DirectoryIteratorException
import java8.nio.file.FileSystem
import java8.nio.file.Path
import java8.nio.file.spi.FileSystemProvider
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.attribute.FileTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import org.mockito.invocation.InvocationOnMock
import org.mockito.stubbing.Answer

class DirectoryContentsTest {

    @Test
    fun emptyDirectory() {
        val fileSystem = DirectoryContentsTestFileSystem()
        val root = fileSystem.directory("root")

        assertEquals(DirectoryContents(0, 0), root.readDirectoryContents())
    }

    @Test
    fun countsNestedFilesAndExcludesDirectorySizes() {
        val fileSystem = DirectoryContentsTestFileSystem()
        val root = fileSystem.directory("root", size = 100_000)
        val topLevelFile = fileSystem.file("top-level", size = 2)
        val nestedDirectory = fileSystem.directory("nested", size = 50_000)
        val nestedFile = fileSystem.file("nested-file", size = 5)
        val emptyFile = fileSystem.file("empty-file", size = 0)
        val deeplyNestedDirectory = fileSystem.directory("deeply-nested", size = 25_000)
        val deeplyNestedFile = fileSystem.file("deeply-nested-file", size = 4)
        fileSystem.setChildren(root, topLevelFile, nestedDirectory)
        fileSystem.setChildren(nestedDirectory, nestedFile, emptyFile, deeplyNestedDirectory)
        fileSystem.setChildren(deeplyNestedDirectory, deeplyNestedFile)

        assertEquals(DirectoryContents(4, 11, 1), root.readDirectoryContents())
    }

    @Test
    fun countsOnlyImmediateFoldersIncludingEmptyFolders() {
        val fileSystem = DirectoryContentsTestFileSystem()
        val root = fileSystem.directory("root")
        val emptyDirectory = fileSystem.directory("empty")
        val nestedDirectory = fileSystem.directory("nested")
        val deeplyNestedDirectory = fileSystem.directory("deeply-nested")
        fileSystem.setChildren(root, emptyDirectory, nestedDirectory)
        fileSystem.setChildren(nestedDirectory, deeplyNestedDirectory)

        assertEquals(DirectoryContents(0, 0, 2), root.readDirectoryContents())
    }

    @Test
    fun fileOnlyDirectoryHasNoFolders() {
        val fileSystem = DirectoryContentsTestFileSystem()
        val root = fileSystem.directory("root")
        fileSystem.setChildren(root, fileSystem.file("file", size = 5))

        assertEquals(DirectoryContents(1, 5, 0), root.readDirectoryContents())
    }

    @Test
    fun countsFilesInsideHiddenOnlyFolders() {
        val fs = DirectoryContentsTestFileSystem()
        val root = fs.directory("root")
        val hidden = fs.directory(".hidden")
        val nestedHidden = fs.directory(".nested")
        fs.setChildren(root, hidden)
        fs.setChildren(hidden, fs.file(".hidden-file", size = 7), nestedHidden)
        fs.setChildren(nestedHidden, fs.file("nested-file", size = 11))

        assertEquals(DirectoryContents(2, 18, 1), root.readDirectoryContents())
    }

    @Test
    fun includesHiddenFilesAndFoldersAlongsideVisibleContents() {
        val fs = DirectoryContentsTestFileSystem()
        val root = fs.directory("root")
        val hidden = fs.directory(".hidden")
        val visible = fs.directory("visible")
        fs.setChildren(root, fs.file(".nomedia", size = 2), hidden, visible)
        fs.setChildren(hidden, fs.file("hidden-content", size = 5))
        fs.setChildren(visible, fs.file("visible-content", size = 13))

        assertEquals(DirectoryContents(3, 20, 2), root.readDirectoryContents())
    }

    @Test
    fun emptyHiddenFolderHasKnownZeroSize() {
        val fs = DirectoryContentsTestFileSystem()
        val root = fs.directory("root")
        fs.setChildren(root, fs.directory(".empty"))

        assertEquals(DirectoryContents(0, 0, 1), root.readDirectoryContents())
    }

    @Test
    fun readsListedEntryAttributesOnlyOnce() {
        val fs = DirectoryContentsTestFileSystem()
        val root = fs.directory("root")
        val hidden = fs.directory(".hidden")
        val file = fs.file("file", 7)
        fs.setChildren(root, hidden)
        fs.setChildren(hidden, file)
        val reads = mutableMapOf<Path, Int>()
        fs.beforeReadAttributes = { path ->
            if (path == hidden || path == file) {
                val count = reads.getOrDefault(path, 0) + 1
                reads[path] = count
                if (count > 1) throw IOException("Listed metadata cannot be fetched again")
            }
        }

        assertEquals(DirectoryContents(1, 7, 1), root.readDirectoryContents())
        assertEquals(mapOf(hidden to 1, file to 1), reads)
    }

    @Test
    fun closesAllStreamsAndUnwrapsIterationFailure() {
        val fs = DirectoryContentsTestFileSystem()
        val root = fs.directory("root")
        val nested = fs.directory("nested")
        fs.setChildren(root, nested)
        val failure = IOException("Cannot list nested contents")
        val closeFailure = IOException("Cannot close root stream")
        fs.failIteratingDirectory(nested, failure)
        fs.failClosingDirectory(root, closeFailure)

        try {
            root.readDirectoryContents()
            throw AssertionError("Expected iteration failure")
        } catch (exception: IOException) {
            assertSame(failure, exception)
            assertEquals(listOf(closeFailure), exception.suppressed.toList())
        }
        assertEquals(listOf(nested, root), fs.closedDirectories)
    }

    @Test
    fun interruptionClosesTheJustOpenedStream() {
        val fs = DirectoryContentsTestFileSystem()
        val root = fs.directory("root")
        fs.afterOpenDirectory = { Thread.currentThread().interrupt() }
        try {
            try {
                root.readDirectoryContents()
                throw AssertionError("Expected interruption")
            } catch (_: InterruptedIOException) {
                assertEquals(listOf(root), fs.closedDirectories)
            }
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun immediateSymbolicVaultAliasIsCountedAsAFolderAndNeverOpened() {
        val fs = DirectoryContentsTestFileSystem()
        val root = fs.directory("root")
        val alias = fs.symbolicLink("alias", 9)
        val vault = fs.directory("vault")
        fs.setChildren(root, alias)
        fs.setChildren(vault, fs.file("vault.cryptomator", 20), fs.file("ciphertext", 100))
        Mockito.doReturn(vault).`when`(alias).toRealPath()

        assertEquals(DirectoryContents(0, 0, 1), root.readDirectoryContents())
        assertFalse(fs.openedDirectories.contains(alias))
        assertFalse(fs.openedDirectories.contains(vault))
    }

    @Test
    fun vaultsAreExcludedFromOrdinaryFolderStatistics() {
        val fs = DirectoryContentsTestFileSystem()
        val root = fs.directory("root")
        val ordinary = fs.file("ordinary", size = 7)
        val vault = fs.directory("vault")
        val marker = fs.file("vault.cryptomator", size = 20)
        val ciphertext = fs.file("ciphertext.c9r", size = 100)
        fs.setChildren(root, ordinary, vault)
        fs.setChildren(vault, marker, ciphertext)

        assertEquals(DirectoryContents(1, 7, 1), root.readDirectoryContents())
        assertFalse(fs.openedDirectories.contains(vault))
        assertEquals(DirectoryContents(0, 0), vault.readDirectoryContents())
        assertFalse(fs.openedDirectories.contains(vault))
    }

    @Test
    fun doesNotFollowDescendantSymbolicLinkCycle() {
        val fileSystem = DirectoryContentsTestFileSystem()
        val root = fileSystem.directory("root")
        val nestedDirectory = fileSystem.directory("nested")
        val nestedFile = fileSystem.file("nested-file", size = 3)
        val cycleLink = fileSystem.symbolicLink("cycle-link", size = 9)
        val unreachableFile = fileSystem.file("unreachable", size = 100)
        fileSystem.setChildren(root, nestedDirectory)
        fileSystem.setChildren(nestedDirectory, nestedFile, cycleLink)
        // If the walker followed the link back to the root, this entry would be counted again.
        fileSystem.setChildren(cycleLink, unreachableFile)

        assertEquals(DirectoryContents(2, 12, 1), root.readDirectoryContents())
        assertFalse(fileSystem.openedDirectories.contains(cycleLink))
    }

    @Test
    fun directorySymbolicLinkRootUsesTargetContents() {
        val fileSystem = DirectoryContentsTestFileSystem()
        val rootLink = fileSystem.symbolicLink("root-link", size = 4)
        val targetFile = fileSystem.file("target-file", size = 7)
        val targetDirectory = fileSystem.directory("target-directory", size = 30_000)
        val nestedFile = fileSystem.file("nested-file", size = 6)
        fileSystem.setChildren(rootLink, targetFile, targetDirectory)
        fileSystem.setChildren(targetDirectory, nestedFile)

        assertEquals(DirectoryContents(2, 13, 1), rootLink.readDirectoryContents())
        assertTrue(fileSystem.openedDirectories.contains(rootLink))
    }

    @Test
    fun propagatesFailureOpeningNestedDirectory() {
        val fileSystem = DirectoryContentsTestFileSystem()
        val root = fileSystem.directory("root")
        val failedDirectory = fileSystem.directory("failed")
        val expectedException = IOException("failed subtree")
        fileSystem.setChildren(root, failedDirectory)
        fileSystem.failOpeningDirectory(failedDirectory, expectedException)

        try {
            root.readDirectoryContents()
            throw AssertionError("Expected the directory traversal to fail")
        } catch (exception: IOException) {
            assertSame(expectedException, exception)
        }
    }

    @Test
    fun rejectsPreInterruptedThreadBeforeOpeningDirectory() {
        val fileSystem = DirectoryContentsTestFileSystem()
        val root = fileSystem.directory("root")
        Thread.currentThread().interrupt()
        try {
            try {
                root.readDirectoryContents()
                throw AssertionError("Expected interrupted traversal")
            } catch (_: InterruptedIOException) {
                assertTrue(fileSystem.openedDirectories.isEmpty())
            }
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun rejectsInterruptionDuringTraversal() {
        val fileSystem = DirectoryContentsTestFileSystem()
        val root = fileSystem.directory("root")
        val file = fileSystem.file("file", size = 1)
        fileSystem.setChildren(root, file)
        fileSystem.beforeReadAttributes = { path ->
            if (path == file) {
                Thread.currentThread().interrupt()
            }
        }
        try {
            try {
                root.readDirectoryContents()
                throw AssertionError("Expected interrupted traversal")
            } catch (_: InterruptedIOException) {
                assertTrue(Thread.currentThread().isInterrupted)
            }
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun rejectsInterruptionWhileOpeningEmptyRootDirectory() {
        val fileSystem = DirectoryContentsTestFileSystem()
        val root = fileSystem.directory("root")
        fileSystem.afterOpenDirectory = { Thread.currentThread().interrupt() }
        try {
            try {
                root.readDirectoryContents()
                throw AssertionError("Expected interrupted traversal")
            } catch (_: InterruptedIOException) {
                assertTrue(Thread.currentThread().isInterrupted)
            }
        } finally {
            Thread.interrupted()
        }
    }
}

/** A provider-independent fake filesystem for exercising the real Files.walkFileTree traversal. */
internal class DirectoryContentsTestFileSystem {

    private val attributes = mutableMapOf<Path, BasicFileAttributes>()
    private val children = mutableMapOf<Path, List<Path>>()
    private val resolvedPaths = mutableMapOf<Pair<Path, String>, Path>()
    private val directoryFailures = mutableMapOf<Path, IOException>()
    private val iterationFailures = mutableMapOf<Path, IOException>()
    private val closeFailures = mutableMapOf<Path, IOException>()
    val openedDirectories = mutableListOf<Path>()
    val closedDirectories = mutableListOf<Path>()
    var beforeReadAttributes: ((Path) -> Unit)? = null
    var afterOpenDirectory: ((Path) -> Unit)? = null

    private val provider = Mockito.mock(
        FileSystemProvider::class.java,
        Answer { invocation -> answerProviderCall(invocation) }
    )
    private val fileSystem = Mockito.mock(FileSystem::class.java)

    init {
        Mockito.`when`(fileSystem.provider()).thenReturn(provider)
    }

    fun directory(name: String, size: Long = 1_000): Path =
        path(name, TestAttributes(isDirectory = true, size = size))

    fun file(name: String, size: Long): Path =
        path(name, TestAttributes(size = size))

    fun symbolicLink(name: String, size: Long): Path =
        path(name, TestAttributes(isSymbolicLink = true, size = size))

    fun setChildren(directory: Path, vararg children: Path) {
        this.children[directory] = children.toList()
        children.forEach { Mockito.`when`(it.parent).thenReturn(directory) }
    }

    fun failOpeningDirectory(directory: Path, exception: IOException) {
        directoryFailures[directory] = exception
    }

    fun failIteratingDirectory(directory: Path, exception: IOException) {
        iterationFailures[directory] = exception
    }

    fun failClosingDirectory(directory: Path, exception: IOException) {
        closeFailures[directory] = exception
    }

    private fun path(name: String, fileAttributes: BasicFileAttributes): Path =
        Mockito.mock(Path::class.java).also { path ->
            Mockito.`when`(path.fileSystem).thenReturn(fileSystem)
            Mockito.doThrow(UnsupportedOperationException("toRealPath is unavailable"))
                .`when`(path).toRealPath()
            Mockito.`when`(path.toString()).thenReturn(name)
            Mockito.`when`(path.resolve(Mockito.anyString())).thenAnswer { invocation ->
                val childName = invocation.getArgument<String>(0)
                children[path]?.firstOrNull { it.toString() == childName } ?:
                    resolvedPaths.getOrPut(path to childName) {
                        Mockito.mock(Path::class.java).also {
                            Mockito.`when`(it.fileSystem).thenReturn(fileSystem)
                        }
                    }
            }
            attributes[path] = fileAttributes
        }

    private fun answerProviderCall(invocation: InvocationOnMock): Any? =
        when (invocation.method.name) {
            "newDirectoryStream" -> {
                val directory = invocation.getArgument<Path>(0)
                openedDirectories.add(directory)
                directoryFailures[directory]?.let { throw it }
                afterOpenDirectory?.invoke(directory)
                TestDirectoryStream(children[directory].orEmpty(), iterationFailures[directory]) {
                    closedDirectories.add(directory)
                    closeFailures[directory]?.let { throw it }
                }
            }
            "readAttributes" -> {
                val path = invocation.getArgument<Path>(0)
                beforeReadAttributes?.invoke(path)
                attributes[path] ?: throw IOException("No test attributes for $path")
            }
            else -> Mockito.RETURNS_DEFAULTS.answer(invocation)
        }

    private class TestDirectoryStream(
        private val paths: List<Path>,
        private val failure: IOException?,
        private val onClose: () -> Unit
    ) : DirectoryStream<Path> {
        override fun iterator(): MutableIterator<Path> = object : MutableIterator<Path> {
            private val delegate = paths.toMutableList().iterator()

            override fun hasNext(): Boolean {
                failure?.let { throw DirectoryIteratorException(it) }
                return delegate.hasNext()
            }

            override fun next(): Path = delegate.next()

            override fun remove() = delegate.remove()
        }

        override fun close() = onClose()
    }

    private class TestAttributes(
        private val isDirectory: Boolean = false,
        private val isSymbolicLink: Boolean = false,
        private val size: Long
    ) : BasicFileAttributes {
        override fun lastModifiedTime(): FileTime = FileTime.fromMillis(0)

        override fun lastAccessTime(): FileTime = FileTime.fromMillis(0)

        override fun creationTime(): FileTime = FileTime.fromMillis(0)

        override fun isRegularFile(): Boolean = !isDirectory && !isSymbolicLink

        override fun isDirectory(): Boolean = isDirectory

        override fun isSymbolicLink(): Boolean = isSymbolicLink

        override fun isOther(): Boolean = false

        override fun size(): Long = size

        override fun fileKey(): Any? = null
    }
}
