/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.archive.archiver

import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel as JavaSeekableByteChannel
import java.util.Date
import java8.nio.channels.SeekableByteChannel
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class SevenZArchiveWriterTest {
    @Test
    fun writesDirectoriesEmptyFilesUnicodeNamesAndModificationTimes() {
        val content = "7z のファイル".toByteArray(Charsets.UTF_8)
        val modifiedTime = Date(1_700_000_000_000L)
        val data = createArchive(6) { writer ->
            writer.writeEntry("資料", modifiedTime, true, 0, null, 0, null)
            writer.writeEntry(
                "資料/空.txt", modifiedTime, false, 0,
                ByteArrayInputStream(byteArrayOf()), 0, null
            )
            writer.writeEntry(
                "資料/こんにちは.txt", modifiedTime, false, content.size.toLong(),
                ByteArrayInputStream(content), 0, null
            )
        }

        SevenZFile.builder().setSeekableByteChannel(SeekableInMemoryByteChannel(data)).get().use { archive ->
            val entries = archive.entries.toList()
            assertEquals(listOf("資料", "資料/空.txt", "資料/こんにちは.txt"), entries.map { it.name })
            assertTrue(entries[0].isDirectory)
            assertFalse(entries[1].isDirectory)
            assertEquals(0L, entries[1].size)
            assertEquals(modifiedTime, entries[0].lastModifiedDate)
            archive.getInputStream(entries[2]).use { input ->
                assertArrayEquals(content, input.readBytes())
            }
        }
    }

    @Test
    fun passwordEncryptsDataAndRejectsWrongPassword() {
        val content = "秘密の内容".toByteArray(Charsets.UTF_8)
        val data = createArchive(6, password = "passphrase") { writer ->
            writer.writeEntry(
                "secret.txt", null, false, content.size.toLong(),
                ByteArrayInputStream(content), 0, null
            )
        }

        openArchive(data, "passphrase").use { archive ->
            assertArrayEquals(content, archive.getInputStream(archive.entries.first()).readBytes())
        }
        openArchive(data, "wrong password").use { archive ->
            assertThrows(IOException::class.java) {
                archive.getInputStream(archive.entries.first()).readBytes()
            }
        }
    }

    @Test
    fun copyLevelProducesLargerDataThanLzma2ForRepetitiveContent() {
        val content = ByteArray(256 * 1024) { ('a'.code + it % 3).toByte() }
        val copyArchive = createArchive(0) { writer ->
            writer.writeEntry(
                "repetitive.bin", null, false, content.size.toLong(),
                ByteArrayInputStream(content), 0, null
            )
        }
        val compressedArchive = createArchive(6) { writer ->
            writer.writeEntry(
                "repetitive.bin", null, false, content.size.toLong(),
                ByteArrayInputStream(content), 0, null
            )
        }

        assertTrue(copyArchive.size > compressedArchive.size)
        openArchive(copyArchive).use { archive ->
            assertArrayEquals(content, archive.getInputStream(archive.entries.first()).readBytes())
        }
        openArchive(compressedArchive).use { archive ->
            assertArrayEquals(content, archive.getInputStream(archive.entries.first()).readBytes())
        }
    }

    @Test
    fun higherPresetsKeepStrongerMatchSearchWithCappedDictionary() {
        val options = (6..9).map(::newLzma2Options)

        assertEquals(listOf(64, 96, 128, 273), options.map { it.niceLen })
        assertEquals(listOf(8, 8, 8, 8), options.map { it.dictSize / (1024 * 1024) })
    }

    private fun createArchive(
        compressionLevel: Int,
        password: String? = null,
        writeEntries: (SevenZArchiveWriter) -> Unit
    ): ByteArray {
        val channel = SeekableInMemoryByteChannel()
        SevenZArchiveWriter(JavaChannelAdapter(channel), password, compressionLevel).use(writeEntries)
        return channel.array().copyOf(channel.size().toInt())
    }

    private fun openArchive(data: ByteArray, password: String? = null): SevenZFile {
        val builder = SevenZFile.builder().setSeekableByteChannel(SeekableInMemoryByteChannel(data))
        if (password != null) {
            builder.setPassword(password)
        }
        return builder.get()
    }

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
