/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.storageanalysis

import android.system.OsConstants
import java.io.IOException
import java8.nio.file.DirectoryStream
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.attribute.FileTime
import me.zhanghai.android.files.provider.linux.LinuxFileKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class StorageAnalysisScannerTest {
    @Test
    fun scanBoundsLargestFilesAndFindsOnlySameContentDuplicates() {
        val fileAccess = FakeFileAccess()
        val largeFiles = (0 until 120).map { index ->
            fileAccess.file("large-$index", 1_000L - index)
        }
        val duplicateA = fileAccess.file("duplicate-a", 20)
        val duplicateB = fileAccess.file("duplicate-b", 20)
        val sameSizeDifferentContent = fileAccess.file("different", 20)
        val symbolicLink = fileAccess.symbolicLink("link", 99)
        val vault = fileAccess.directory("encrypted-vault")
        val vaultContent = fileAccess.file("opaque-ciphertext", 10_000)
        fileAccess.setChildren(fileAccess.root, *(
            largeFiles + listOf(duplicateA, duplicateB, sameSizeDifferentContent, symbolicLink, vault)
        ).toTypedArray())
        fileAccess.setChildren(vault, vaultContent)
        val hashCalls = mutableListOf<Path>()
        val scanner = StorageAnalysisScanner(
            isVaultRoot = { it == vault },
            fileAccess = fileAccess,
            fileHasher = object : StorageAnalysisFileHasher {
                override fun hash(
                    path: Path,
                    fileKey: Any,
                    size: Long,
                    modified: Long,
                    cancellation: ScanCancellation,
                    buffer: ByteArray
                ): String {
                    cancellation.check()
                    hashCalls.add(path)
                    return when (path) {
                        duplicateA, duplicateB -> "same-content"
                        else -> "different-content:${path}"
                    }
                }
            }
        )

        val result = scanner.scan("fake-root", ScanCancellation())

        assertEquals(100, result.largestFiles.size)
        assertEquals(1_000L, result.largestFiles.first().size)
        assertEquals(901L, result.largestFiles.last().size)
        assertEquals(123L, result.filesVisited)
        assertEquals(1L, result.symbolicLinksSkipped)
        assertEquals(1L, result.opaqueVaultsSkipped)
        assertFalse(result.largestFiles.any { it.name == "opaque-ciphertext" })
        assertEquals(3, hashCalls.size)
        assertEquals(1, result.duplicates.size)
        assertEquals(listOf("duplicate-a", "duplicate-b"),
            result.duplicates.single().files.map { it.name }.sorted())
    }

    @Test
    fun duplicatePassDoesNotHashFileWhoseParentWasReplacedByOutsidePath() {
        val fileAccess = FakeFileAccess()
        val first = fileAccess.file("first", 20)
        val second = fileAccess.file("second", 20)
        val outside = fileAccess.outside("outside-file")
        fileAccess.setChildren(fileAccess.root, first, second)
        val hashCalls = mutableListOf<Path>()
        val scanner = StorageAnalysisScanner(
            isVaultRoot = { false },
            fileAccess = fileAccess,
            fileHasher = object : StorageAnalysisFileHasher {
                override fun hash(
                    path: Path,
                    fileKey: Any,
                    size: Long,
                    modified: Long,
                    cancellation: ScanCancellation,
                    buffer: ByteArray
                ): String {
                    hashCalls.add(path)
                    return "identical"
                }
            }
        )

        val result = scanner.scan("fake-root", ScanCancellation()) { progress ->
            if (progress.phase == ScanPhase.CHECKING_DUPLICATES) fileAccess.resolveTo(first, outside)
        }

        assertEquals(listOf(second), hashCalls)
        assertTrue(result.duplicates.isEmpty())
    }

    @Test
    fun openFileIdentityRequiresSameRegularFileDeviceAndInode() {
        val key = LinuxFileKey(1, 2)
        assertTrue(isExpectedOpenFile(key, 10, 2_500, 1, 2, OsConstants.S_IFREG, 10, 2))
        assertFalse(isExpectedOpenFile(key, 10, 2_500, 1, 3, OsConstants.S_IFREG, 10, 2))
        assertFalse(isExpectedOpenFile(key, 10, 2_500, 2, 2, OsConstants.S_IFREG, 10, 2))
        assertFalse(isExpectedOpenFile(key, 10, 2_500, 1, 2, OsConstants.S_IFDIR, 10, 2))
        assertFalse(isExpectedOpenFile(key, 10, 2_500, 1, 2, OsConstants.S_IFREG, 11, 2))
    }
}

private class FakeFileAccess : StorageAnalysisFileAccess {
    val root: Path = path("selected-storage", null, inRoot = true)
    private val attributes = HashMap<Path, BasicFileAttributes>()
    private val children = HashMap<Path, List<Path>>()
    private val realPaths = HashMap<Path, Path>()
    private var nextInode = 1L

    init {
        attributes[root] = attributes(directory = true, size = 0)
    }

    override fun getPath(path: String): Path = root

    override fun resolveRealPath(path: Path): Path = realPaths[path] ?: path

    override fun readAttributes(path: Path): BasicFileAttributes =
        attributes[path] ?: throw IOException("Missing fake attributes for $path")

    override fun newDirectoryStream(path: Path): DirectoryStream<Path> {
        if (path !in attributes || attributes.getValue(path).isDirectory.not()) {
            throw IOException("Not a fake directory: $path")
        }
        return object : DirectoryStream<Path> {
            override fun iterator(): MutableIterator<Path> = children[path].orEmpty().toMutableList().iterator()
            override fun close() = Unit
        }
    }

    fun directory(name: String): Path = path(name, root, true).also {
        attributes[it] = attributes(directory = true, size = 0)
    }

    fun file(name: String, size: Long): Path = path(name, root, true).also {
        attributes[it] = attributes(directory = false, size = size)
    }

    fun symbolicLink(name: String, size: Long): Path = path(name, root, true).also {
        attributes[it] = attributes(directory = false, size = size, symbolicLink = true)
    }

    fun outside(name: String): Path = path(name, null, false)

    fun setChildren(directory: Path, vararg paths: Path) {
        children[directory] = paths.toList()
    }

    fun resolveTo(path: Path, target: Path) {
        realPaths[path] = target
    }

    private fun path(name: String, parent: Path?, inRoot: Boolean): Path {
        val path = Mockito.mock(Path::class.java)
        val filename = Mockito.mock(Path::class.java)
        val pathString = if (parent == null) "/outside/$name" else "${parent}/$name"
        Mockito.`when`(path.toString()).thenReturn(pathString)
        Mockito.`when`(path.normalize()).thenReturn(path)
        Mockito.`when`(path.toAbsolutePath()).thenReturn(path)
        Mockito.`when`(path.startsWith(Mockito.any(Path::class.java))).thenAnswer { invocation ->
            invocation.getArgument<Path>(0) == root && inRoot
        }
        Mockito.`when`(path.fileName).thenReturn(filename)
        Mockito.`when`(filename.toString()).thenReturn(name)
        if (parent != null) Mockito.`when`(path.parent).thenReturn(parent)
        return path
    }

    private fun attributes(directory: Boolean, size: Long, symbolicLink: Boolean = false): BasicFileAttributes {
        val fileAttributes = Mockito.mock(BasicFileAttributes::class.java)
        Mockito.`when`(fileAttributes.isDirectory).thenReturn(directory)
        Mockito.`when`(fileAttributes.isSymbolicLink).thenReturn(symbolicLink)
        Mockito.`when`(fileAttributes.isRegularFile).thenReturn(!directory && !symbolicLink)
        Mockito.`when`(fileAttributes.size()).thenReturn(size)
        Mockito.`when`(fileAttributes.lastModifiedTime()).thenReturn(FileTime.fromMillis(1_000))
        Mockito.`when`(fileAttributes.fileKey()).thenReturn(LinuxFileKey(1, nextInode++))
        return fileAttributes
    }
}
