/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.archive.archiver

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel as JavaSeekableByteChannel
import java.time.Instant
import java.util.Date
import java8.nio.channels.SeekableByteChannel
import java8.nio.file.Paths
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.archive.ArchivePasswordRequiredException
import me.zhanghai.android.files.provider.archive.archiveFile
import me.zhanghai.android.files.provider.archive.isArchivePath
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ArchiveReaderSevenZTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
    }

    @Test
    fun readsPlainSevenZIncludingDirectoriesAndEmptyFiles() {
        val contents = "7z の内容".toByteArray(Charsets.UTF_8)
        val archiveFile = createArchive(null, contents)
        newReader(archiveFile, emptyList()).use { reader ->
            assertFalse(reader.hasEncryptedEntries)
            assertTrue(reader.readEntry()!!.isDirectory)
            assertEquals(0L, reader.readEntry()!!.size)
            assertEquals("資料/こんにちは.txt", reader.readEntry()!!.name)
            assertArrayEquals(contents, reader.newDataInputStream().readBytes())
        }
    }

    @Test
    fun promptsForMissingAndIncorrectPasswordsAndReadsWithCorrectPassword() {
        val contents = "秘密の内容".toByteArray(Charsets.UTF_8)
        val archiveFile = createArchive("correct", contents)
        val missingPasswordException = assertThrows(ArchivePasswordRequiredException::class.java) {
            newReader(archiveFile, emptyList()).use { reader ->
                reader.readEntry()
                reader.readEntry()
                reader.readEntry()
                reader.newDataInputStream().readBytes()
            }
        }
        assertNotNull(missingPasswordException.message)
        assertTrue(missingPasswordException.path.isArchivePath)
        assertEquals(Paths.get(archiveFile.path), missingPasswordException.path.archiveFile)

        val incorrectPasswordException = assertThrows(ArchivePasswordRequiredException::class.java) {
            newReader(archiveFile, listOf("incorrect")).use { reader ->
                reader.readEntry()
                reader.readEntry()
                reader.readEntry()
                reader.newDataInputStream().readBytes()
            }
        }
        assertNotNull(incorrectPasswordException.message)
        assertTrue(incorrectPasswordException.path.isArchivePath)
        assertEquals(Paths.get(archiveFile.path), incorrectPasswordException.path.archiveFile)

        newReader(archiveFile, listOf("correct")).use { reader ->
            assertTrue(reader.hasEncryptedEntries)
            reader.readEntry()
            reader.readEntry()
            reader.readEntry()
            assertArrayEquals(contents, reader.newDataInputStream().readBytes())
        }
    }

    @Test
    fun closesSeekableChannelWhenReaderCloses() {
        val archiveFile = createArchive("correct", "content".toByteArray(Charsets.UTF_8))
        val bytes = archiveFile.readBytes()
        val channel = SeekableInMemoryByteChannel(bytes)
        val reader = SevenZArchiveReader(
            Paths.get(archiveFile.path), JavaChannelAdapter(channel), listOf("correct")
        )

        reader.close()

        assertFalse(channel.isOpen)
    }

    private fun createArchive(password: String?, contents: ByteArray): File {
        val file = File.createTempFile("archive-reader", ".7z")
        file.deleteOnExit()
        val channel = java.nio.file.Files.newByteChannel(
            file.toPath(), java.nio.file.StandardOpenOption.WRITE,
            java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
        )
        try {
            SevenZArchiveWriter(JavaChannelAdapter(channel), password, 6).use { writer ->
                val modifiedTime = Date.from(Instant.ofEpochSecond(1_700_000_000L))
                writer.writeEntry("資料", modifiedTime, true, 0, null, 0, null)
                writer.writeEntry(
                    "資料/空.txt", modifiedTime, false, 0,
                    ByteArrayInputStream(byteArrayOf()), 0, null
                )
                writer.writeEntry(
                    "資料/こんにちは.txt", modifiedTime, false, contents.size.toLong(),
                    ByteArrayInputStream(contents), 0, null
                )
            }
        } catch (e: IOException) {
            channel.close()
            throw e
        }
        return file
    }

    private fun newReader(file: File, passwords: List<String>) = SevenZArchiveReader(
        Paths.get(file.path), JavaChannelAdapter(SeekableInMemoryByteChannel(file.readBytes())), passwords
    )

    private class JavaChannelAdapter(
        private val channel: JavaSeekableByteChannel
    ) : SeekableByteChannel {
        override fun read(dst: ByteBuffer): Int = channel.read(dst)

        override fun write(src: ByteBuffer): Int = channel.write(src)

        override fun position(): Long = channel.position()

        override fun position(newPosition: Long): JavaChannelAdapter {
            channel.position(newPosition)
            return this
        }

        override fun size(): Long = channel.size()

        override fun truncate(size: Long): JavaChannelAdapter {
            channel.truncate(size)
            return this
        }

        override fun isOpen(): Boolean = channel.isOpen

        override fun close() = channel.close()
    }
}
