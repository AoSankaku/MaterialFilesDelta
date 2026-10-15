/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.archive

import android.app.Application
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java8.nio.channels.SeekableByteChannel
import java8.nio.file.FileSystem
import java8.nio.file.Path
import java8.nio.file.spi.FileSystemProvider
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.common.newDirectoryStream
import me.zhanghai.android.files.provider.common.newInputStream
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anySet
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class IncompleteZipFileSystemTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test
    fun listsAndOpensCompletedEntriesThroughArchiveFileSystem() {
        val zip = createZip()
        val fixture = Fixture(zip.bytes.copyOf(zip.partialSize))
        val root = fixture.file.createArchiveRootPath()
        try {
            assertEquals(listOf("first.txt"), children(root))
            assertArrayEquals(
                "first entry".toByteArray(),
                root.resolve("first.txt").newInputStream().use { it.readBytes() }
            )
        } finally {
            root.fileSystem.close()
        }
    }

    @Test
    fun refreshIncludesEntriesCompletedByFurtherDownload() {
        val zip = createZip()
        val fixture = Fixture(zip.bytes.copyOf(zip.partialSize))
        val root = fixture.file.createArchiveRootPath()
        try {
            assertEquals(listOf("first.txt"), children(root))

            fixture.bytes = zip.bytes.copyOf(zip.localEntriesSize)
            root.archiveRefresh()

            assertEquals(listOf("first.txt", "last.txt"), children(root))
            assertArrayEquals(
                "last entry".toByteArray(),
                root.resolve("last.txt").newInputStream().use { it.readBytes() }
            )
        } finally {
            root.fileSystem.close()
        }
    }

    private fun children(root: Path): List<String> = root.newDirectoryStream().use { stream ->
        stream.map { it.fileName.toString() }
    }

    private data class ZipFixture(
        val bytes: ByteArray,
        val partialSize: Int,
        val localEntriesSize: Int
    )

    private fun createZip(): ZipFixture {
        val bytes = ByteArrayOutputStream()
        var partialSize = 0
        var localEntriesSize = 0
        ZipOutputStream(bytes).use { zip ->
            for ((name, contents) in listOf("first.txt" to "first entry", "last.txt" to "last entry")) {
                val data = contents.toByteArray()
                zip.putNextEntry(ZipEntry(name).apply {
                    method = ZipEntry.STORED
                    size = data.size.toLong()
                    compressedSize = size
                    crc = CRC32().apply { update(data) }.value
                })
                if (name == "last.txt") partialSize = bytes.size() + 2
                zip.write(data)
                zip.closeEntry()
            }
            localEntriesSize = bytes.size()
        }
        return ZipFixture(bytes.toByteArray(), partialSize, localEntriesSize)
    }

    private class Fixture(var bytes: ByteArray) {
        val file: Path = Mockito.mock(Path::class.java)

        init {
            val provider = Mockito.mock(FileSystemProvider::class.java)
            val fileSystem = Mockito.mock(FileSystem::class.java)
            Mockito.`when`(file.fileSystem).thenReturn(fileSystem)
            Mockito.`when`(fileSystem.provider()).thenReturn(provider)
            Mockito.`when`(file.toString()).thenReturn("download.zip")
            Mockito.`when`(file.toUri()).thenReturn(URI("file:///download.zip"))
            Mockito.doAnswer { MemoryChannel(bytes) }.`when`(provider)
                .newByteChannel(eq(file), anySet())
            Mockito.doAnswer { ByteArrayInputStream(bytes) }.`when`(provider)
                .newInputStream(file)
        }
    }

    private class MemoryChannel(bytes: ByteArray) : SeekableByteChannel {
        private val channel = SeekableInMemoryByteChannel(bytes)

        override fun read(dst: ByteBuffer): Int = channel.read(dst)
        override fun write(src: ByteBuffer): Int = channel.write(src)
        override fun position(): Long = channel.position()
        override fun position(newPosition: Long): MemoryChannel = apply { channel.position(newPosition) }
        override fun size(): Long = channel.size()
        override fun truncate(size: Long): MemoryChannel = apply { channel.truncate(size) }
        override fun isOpen(): Boolean = channel.isOpen
        override fun close() = channel.close()
    }
}
