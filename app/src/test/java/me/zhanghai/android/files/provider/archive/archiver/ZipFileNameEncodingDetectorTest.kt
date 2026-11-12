/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.archive.archiver

import android.app.Application
import java.io.ByteArrayOutputStream
import java.io.InterruptedIOException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java8.nio.channels.SeekableByteChannel
import java8.nio.file.Paths
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.archive.ArchivePasswordRequiredException
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import org.apache.commons.compress.archivers.zip.UnicodePathExtraField
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ZipFileNameEncodingDetectorTest {
    private val japanese = "日本語フォルダ/写真.jpg"
    private val cp932 = Charset.forName("windows-31j")

    @Test fun suggestsJapaneseEncodingForACompleteZipWithoutUnicodeMetadata() {
        val bytes = zip(japanese.toByteArray(cp932), "ascii.txt".toByteArray())
        MemoryChannel(bytes).use { channel ->
            val suggestion = ZipFileNameEncodingDetector.detect(channel, Charsets.UTF_8)!!
            assertEquals(cp932, Charset.forName(suggestion.charsetName))
            assertEquals(japanese, suggestion.repairedName)
            assertTrue(suggestion.originalName.contains('\uFFFD'))
            assertTrue("The caller owns the source channel", channel.isOpen)
        }
    }

    @Test fun recognizesJapaneseBackslashBytePairsAndWindowsSpecificCharacters() {
        val name = "表紙ソフト/①㈱.jpg"
        assertEquals(name, detect(zip(name.toByteArray(cp932)))!!.repairedName)
    }

    @Test fun preservesValidUnflaggedUtf8AndDeliberateReplacementCharacters() {
        for (name in listOf(japanese, "�T���l.jpg", "normal/file.jpg")) {
            assertNull(detect(zip(name.toByteArray(Charsets.UTF_8))))
        }
    }

    @Test fun preservesUtf8FlaggedNamesEvenWhenTheirBytesAreInvalid() {
        assertNull(detect(zip(japanese.toByteArray(cp932), utf8Flag = true)))
    }

    @Test fun honorsAValidUnicodePathExtraField() {
        val raw = japanese.toByteArray(cp932)
        assertNull(detect(zip(raw, unicodeExtra = UnicodePathExtraField(japanese, raw))))
    }

    @Test fun aStaleUnicodePathExtraDoesNotHideRecoverableJapaneseNames() {
        val raw = japanese.toByteArray(cp932)
        val extra = UnicodePathExtraField("incorrect.jpg", "different".toByteArray())
        assertEquals(japanese, detect(zip(raw, unicodeExtra = extra))!!.repairedName)
    }

    @Test fun doesNotSuggestAnArchiveWideChangeForMixedUnflaggedEncodings() {
        assertNull(detect(zip(japanese.toByteArray(cp932), "別の画像.jpg".toByteArray())))
    }

    @Test fun doesNotGuessForInvalidJapaneseBytesOrNonJapaneseLegacyNames() {
        assertNull(detect(zip(byteArrayOf(0x81.toByte()))))
        assertNull(detect(zip(byteArrayOf(0xE9.toByte(), 0x2E, 0x6A, 0x70, 0x67))))
    }

    @Test fun incompleteAndNonZipSourcesHaveNoProposal() {
        val complete = zip(japanese.toByteArray(cp932))
        assertNull(detect(complete.copyOf(complete.size - 30)))
        assertNull(detect("not a zip".toByteArray()))
    }

    @Test fun aChosenJapaneseEncodingIsNotPromptedAgain() {
        MemoryChannel(zip(japanese.toByteArray(cp932))).use {
            assertNull(ZipFileNameEncodingDetector.detect(it, cp932))
        }
    }

    @Test
    @Config(sdk = [23])
    fun olderAndroidKeepsTheExistingArchiveReaderAvailable() {
        assertNull(detect(zip(japanese.toByteArray(cp932))))
    }

    @Test fun interruptionIsNotTreatedAsAnUnrecognizedArchive() {
        try {
            Thread.currentThread().interrupt()
            assertThrows(InterruptedIOException::class.java) {
                detect(zip(japanese.toByteArray(cp932)))
            }
        } finally {
            Thread.interrupted()
        }
    }

    @Test fun optionalProbeDoesNotBreakStreamReadableOrUnsupportedSources() {
        assertNull(ZipFileNameEncodingDetector.detect(Charsets.UTF_8) {
            throw IOException("Only stream access is available")
        })
        assertNull(ZipFileNameEncodingDetector.detect(Charsets.UTF_8) {
            throw UnsupportedOperationException("Seekable channels unavailable")
        })
    }

    @Test fun optionalProbePreservesWrappedInterruptionAndPasswordRequests() {
        val interruption = InterruptedIOException("cancelled")
        assertSame(interruption, assertThrows(InterruptedIOException::class.java) {
            ZipFileNameEncodingDetector.detect(Charsets.UTF_8) { throw IOException(interruption) }
        })
        TestFileSystemProvider.install()
        val password = ArchivePasswordRequiredException(
            Paths.get("/tmp/password.zip").createArchiveRootPath(), "password required"
        )
        assertSame(password, assertThrows(ArchivePasswordRequiredException::class.java) {
            ZipFileNameEncodingDetector.detect(Charsets.UTF_8) { throw IOException(password) }
        })
    }

    private fun detect(bytes: ByteArray): ArchiveNameEncodingSuggestion? =
        MemoryChannel(bytes).use { ZipFileNameEncodingDetector.detect(it, Charsets.UTF_8) }

    private fun zip(
        vararg names: ByteArray,
        unicodeExtra: UnicodePathExtraField? = null,
        utf8Flag: Boolean = false
    ): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipArchiveOutputStream(bytes).use { output ->
            output.setEncoding("ISO-8859-1")
            output.setUseLanguageEncodingFlag(false)
            output.setCreateUnicodeExtraFields(ZipArchiveOutputStream.UnicodeExtraFieldPolicy.NEVER)
            for (raw in names) {
                val entry = ZipArchiveEntry(raw.toString(Charsets.ISO_8859_1))
                if (unicodeExtra != null) entry.addExtraField(unicodeExtra)
                output.putArchiveEntry(entry)
                output.write(byteArrayOf(1, 2, 3))
                output.closeArchiveEntry()
            }
        }
        return bytes.toByteArray().also { result ->
            if (utf8Flag) {
                for (index in 0 until result.size - 9) {
                    if (result[index] == 0x50.toByte() && result[index + 1] == 0x4B.toByte()) {
                        val kind = result[index + 2].toInt() and 0xff
                        val offset = when (kind) { 3 -> 6; 1 -> 8; else -> continue }
                        result[index + offset + 1] =
                            (result[index + offset + 1].toInt() or 0x08).toByte()
                    }
                }
            }
        }
    }

    private class MemoryChannel(bytes: ByteArray) : SeekableByteChannel {
        private val channel = SeekableInMemoryByteChannel(bytes)
        override fun read(dst: ByteBuffer) = channel.read(dst)
        override fun write(src: ByteBuffer) = channel.write(src)
        override fun position() = channel.position()
        override fun position(newPosition: Long) = apply { channel.position(newPosition) }
        override fun size() = channel.size()
        override fun truncate(size: Long) = apply { channel.truncate(size) }
        override fun isOpen() = channel.isOpen
        override fun close() = channel.close()
    }
}
