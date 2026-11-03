/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.archive

import android.app.Application
import java.io.ByteArrayInputStream
import me.zhanghai.android.files.provider.common.toByteString
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class NestedArchiveFileSystemTest {
    @Before
    fun setUp() {
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test
    fun repeatedReadsReuseTheNestedSourceAndRefreshReplacesIt() {
        var bytes = encryptedArchive("first")
        var sourceOpens = 0
        val parent = mock(ArchiveFileSystem::class.java)
        val archiveFile = ArchivePath(parent, "/inner.7z".toByteString())
        `when`(parent.provider()).thenReturn(ArchiveFileSystemProvider)
        `when`(parent.newInputStream(archiveFile)).thenAnswer {
            ++sourceOpens
            ByteArrayInputStream(bytes)
        }
        val fileSystem = ArchiveFileSystem(ArchiveFileSystemProvider, archiveFile)
        val cacheDir = RuntimeEnvironment.getApplication().cacheDir
        val initialFiles = cacheDir.listFiles()!!.toSet()
        try {
            fileSystem.addPassword("secret")
            val root = fileSystem.rootDirectory
            assertEquals(listOf(root.resolve("text.txt")), fileSystem.getDirectoryChildren(root))
            repeat(12) {
                fileSystem.newInputStream(root.resolve("text.txt")).use {
                    assertEquals("first", it.reader().readText())
                }
            }
            assertEquals(1, sourceOpens)

            bytes = encryptedArchive("updated")
            fileSystem.refresh()
            fileSystem.newInputStream(root.resolve("text.txt")).use {
                assertEquals("updated", it.reader().readText())
            }
            assertEquals(2, sourceOpens)
        } finally {
            fileSystem.close()
        }
        assertTrue(cacheDir.listFiles()!!.toSet().subtract(initialFiles).isEmpty())
    }

    @Test
    fun nestedSevenZRequestsItsOwnPasswordAndCanBeOpenedAfterRetry() {
        val bytes = encryptedArchive("secret contents")
        val parent = mock(ArchiveFileSystem::class.java)
        val archiveFile = ArchivePath(parent, "/inner.7z".toByteString())
        `when`(parent.provider()).thenReturn(ArchiveFileSystemProvider)
        `when`(parent.newInputStream(archiveFile)).thenReturn(ByteArrayInputStream(bytes))
        val fileSystem = ArchiveFileSystem(ArchiveFileSystemProvider, archiveFile)
        try {
            val root = fileSystem.rootDirectory
            val missingPasswordException = assertThrows(ArchivePasswordRequiredException::class.java) {
                fileSystem.getDirectoryChildren(root)
            }
            assertEquals(root, missingPasswordException.path)
            assertEquals(archiveFile, missingPasswordException.path.archiveFile)

            val entry = root.resolve("text.txt")
            fileSystem.addPassword("incorrect")
            val incorrectPasswordException = assertThrows(ArchivePasswordRequiredException::class.java) {
                fileSystem.newInputStream(entry).use { it.readBytes() }
            }
            assertEquals(entry, incorrectPasswordException.path)

            fileSystem.addPassword("secret")
            assertEquals(listOf(entry), fileSystem.getDirectoryChildren(root))
            fileSystem.newInputStream(entry).use { assertEquals("secret contents", it.reader().readText()) }
        } finally {
            fileSystem.close()
        }
    }

    @Test
    fun passwordRequiredByContainingArchiveKeepsItsOriginalTarget() {
        val parent = mock(ArchiveFileSystem::class.java)
        val archiveFile = ArchivePath(parent, "/inner.7z".toByteString())
        val parentPath = ArchivePath(parent, "/outer.7z".toByteString())
        val parentPasswordException = ArchivePasswordRequiredException(parentPath, "password")
        `when`(parent.provider()).thenReturn(ArchiveFileSystemProvider)
        `when`(parent.newInputStream(archiveFile)).thenThrow(parentPasswordException)
        val fileSystem = ArchiveFileSystem(ArchiveFileSystemProvider, archiveFile)
        try {
            val thrown = assertThrows(ArchivePasswordRequiredException::class.java) {
                fileSystem.getDirectoryChildren(fileSystem.rootDirectory)
            }
            assertSame(parentPasswordException, thrown)
            assertEquals(parentPath, thrown.path)
        } finally {
            fileSystem.close()
        }
    }

    private fun encryptedArchive(contents: String): ByteArray {
        val channel = SeekableInMemoryByteChannel()
        SevenZOutputFile(channel, "secret".toCharArray()).use { archive ->
            archive.putArchiveEntry(SevenZArchiveEntry().apply {
                name = "text.txt"
                size = contents.toByteArray().size.toLong()
            })
            archive.write(contents.toByteArray())
            archive.closeArchiveEntry()
            archive.finish()
            return channel.array().copyOf(channel.size().toInt())
        }
    }
}
