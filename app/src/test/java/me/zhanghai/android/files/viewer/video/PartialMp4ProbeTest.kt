/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.video

import java.nio.ByteBuffer
import java.nio.channels.NonWritableChannelException
import java8.nio.channels.SeekableByteChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PartialMp4ProbeTest {
    @Test
    fun recognizesDownloadSuffixesWithoutTrustingTheirNames() {
        assertTrue(PartialMp4Probe.isDownloadName("clip.MP4.PART"))
        assertTrue(PartialMp4Probe.isDownloadName("Unconfirmed 347.crdownload"))
        assertTrue(PartialMp4Probe.isDownloadName("video.mp4.!qB"))
        assertFalse(PartialMp4Probe.isDownloadName("clip.mp4"))
        assertFalse(PartialMp4Probe.isDownloadName("clip.mp4.part.backup"))

        assertNull(inspect("This is not a movie.ftyp.mp4".toByteArray()))
        assertNull(inspect(fileType("junk")))
        assertNull(inspect(fileType("isom").dropLast(1).toByteArray()))
        assertNull(inspect(fileType("isom", "\u0000\u0000\u0000\u0000")))
        assertNull(inspect(box("ftyp", ByteArray(6))))
    }

    @Test
    fun doesNotTreatStillImageOrAudioBrandsAsAMovieDownload() {
        assertNull(inspect(fileType("avif", "isom", "av01") + movieBox()))
        assertNull(inspect(fileType("isom", "heic") + movieBox()))
        assertNull(inspect(fileType("M4A ", "mp42") + movieBox()))

        val video = box("free") + fileType("zzzz", "mp42") + movieBox()
        assertEquals(PartialMp4Info(video.size.toLong(), true, false), inspect(video))
    }

    @Test
    fun distinguishesIncompleteIndexFromIncompleteMedia() {
        val media = box("mdat", ByteArray(100))
        val movie = movieBox()
        val endIndexed = fileType() + media + movie
        val endIndexedPart = endIndexed.copyOf(endIndexed.size - movie.size + 9)
        assertEquals(
            PartialMp4Info(endIndexedPart.size.toLong(), false, true, hasMediaData = true),
            inspect(endIndexedPart)
        )
        assertEquals(
            PartialMp4Info(endIndexed.size.toLong(), true, false, hasMediaData = true), inspect(endIndexed)
        )

        val beginningIndexedPart = fileType() + movie + media.copyOf(12)
        assertEquals(
            PartialMp4Info(beginningIndexedPart.size.toLong(), true, true, hasMediaData = true),
            inspect(beginningIndexedPart)
        )
        val onlyFileType = fileType()
        assertEquals(PartialMp4Info(onlyFileType.size.toLong(), false, false), inspect(onlyFileType))
    }

    @Test
    fun handlesFragmentBoundariesExtendedAndEndOfFileSizes() {
        val fragment = box("moof", box("traf")) + box("mdat", ByteArray(16))
        val complete = fileType("iso5", "dash") + movieBox() + fragment
        val interrupted = complete + fragment.copyOf(6)
        assertEquals(
            PartialMp4Info(complete.size.toLong(), true, false, isFragmented = true, hasMediaData = true),
            inspect(complete)
        )
        assertEquals(
            PartialMp4Info(interrupted.size.toLong(), true, true, isFragmented = true, hasMediaData = true),
            inspect(interrupted)
        )

        val extendedMedia = ByteBuffer.allocate(16).putInt(1).put("mdat".toByteArray())
            .putLong(500L).array()
        val withMissingMedia = complete + extendedMedia
        assertEquals(
            PartialMp4Info(withMissingMedia.size.toLong(), true, true, isFragmented = true, hasMediaData = true),
            inspect(withMissingMedia)
        )
        assertEquals(
            PartialMp4Info(withMissingMedia.size.toLong() - 6, true, true, isFragmented = true, hasMediaData = true),
            inspect(withMissingMedia.copyOf(withMissingMedia.size - 6))
        )

        val endOfFileMedia = ByteBuffer.allocate(20).putInt(0).put("mdat".toByteArray()).array()
        val withEndOfFileSize = complete + endOfFileMedia
        assertEquals(
            PartialMp4Info(withEndOfFileSize.size.toLong(), true, false, isFragmented = true, hasMediaData = true),
            inspect(withEndOfFileSize)
        )
    }

    @Test
    fun recognizesFragmentationFromInitOrTruncatedMoofAndDistinguishesAnEmptyMdat() {
        val initialization = fileType("iso5") + movieBox(fragmented = true)
        val initInfo = requireNotNull(inspect(initialization))
        assertTrue(initInfo.isFragmented)
        assertFalse(initInfo.hasMediaData)

        val moof = box("moof", box("traf"))
        val incompleteFragment = requireNotNull(inspect(fileType() + movieBox() + moof.copyOf(8)))
        assertTrue(incompleteFragment.isFragmented)
        assertTrue(incompleteFragment.isTruncated)
        assertFalse(incompleteFragment.hasMediaData)

        val headerOnly = initialization + moof + box("mdat", ByteArray(7)).copyOf(8)
        assertFalse(requireNotNull(inspect(headerOnly)).hasMediaData)
        assertTrue(requireNotNull(inspect(headerOnly + byteArrayOf(9))).hasMediaData)
    }

    @Test
    fun findsCompleteFragmentIndexIncludingAfterTheScanBudget() {
        val prefix = fileType("iso5") + movieBox(fragmented = true) + box("mdat", byteArrayOf(1))
        val index = box("mfra", box("mfro", ByteBuffer.allocate(8).putInt(0).putInt(24).array()))
        val partialIndex = index.copyOf(index.size - 1)
        assertTrue(requireNotNull(inspect(prefix + index)).hasFinalFragmentIndex)
        assertFalse(requireNotNull(inspect(prefix + partialIndex)).hasFinalFragmentIndex)

        val padding = ByteBuffer.allocate(200 * 8)
        repeat(200) { padding.put(box("free")) }
        assertTrue(requireNotNull(inspect(prefix + padding.array() + index)).hasFinalFragmentIndex)
        assertFalse(requireNotNull(inspect(prefix + padding.array() + partialIndex)).hasFinalFragmentIndex)
    }

    @Test
    fun keepsRecognizedFastStartMetadataAfterAMalformedTail() {
        val invalidMedia = ByteBuffer.allocate(16).putInt(1).put("mdat".toByteArray())
            .putLong(-1L).array()
        assertNull(inspect(fileType() + invalidMedia))

        val video = fileType() + movieBox() + invalidMedia
        assertEquals(PartialMp4Info(video.size.toLong(), true, false), inspect(video))
    }

    @Test
    fun snapshotsSizeAndSkipsMediaPayloadEvenWhenChannelOnlyReturnsShortReads() {
        val fileType = fileType()
        val media = box("mdat", ByteArray(2_000_000))
        val beforeGrowth = fileType + media.copyOf(20)
        val afterGrowth = fileType + media + movieBox()
        val channel = ReadOnlyChannel(beforeGrowth, readLimit = 3, replacement = afterGrowth)

        assertEquals(
            PartialMp4Info(beforeGrowth.size.toLong(), false, true, hasMediaData = true),
            PartialMp4Probe.inspect(channel)
        )
        channel.bytesRead = 0
        assertEquals(
            PartialMp4Info(afterGrowth.size.toLong(), true, false, hasMediaData = true),
            PartialMp4Probe.inspect(channel)
        )
        assertEquals(fileType.size + 24, channel.bytesRead)
        assertTrue(channel.isOpen())
    }

    @Test
    fun scanBudgetNeverReportsAnIndexMissingBeyondTheScannedPrefix() {
        val padding = ByteBuffer.allocate(200 * 8)
        repeat(200) { padding.put(box("free")) }
        assertNull(inspect(fileType() + padding.array() + movieBox()))

        val data = fileType() + movieBox() + padding.array()
        val channel = ReadOnlyChannel(data)
        assertEquals(PartialMp4Info(data.size.toLong(), true, false), PartialMp4Probe.inspect(channel))
        assertTrue(channel.bytesRead < 1200)
    }

    private fun inspect(bytes: ByteArray): PartialMp4Info? =
        ReadOnlyChannel(bytes).use { PartialMp4Probe.inspect(it) }

    private fun fileType(major: String = "isom", vararg compatible: String): ByteArray = box(
        "ftyp", ByteBuffer.allocate(8 + compatible.size * 4).apply {
            put(major.toByteArray())
            putInt(0)
            compatible.forEach { put(it.toByteArray()) }
        }.array()
    )

    private fun movieBox(fragmented: Boolean = false): ByteArray {
        val header = box("mvhd")
        return box("moov", if (fragmented) header + box("mvex", box("trex")) else header)
    }

    private fun box(type: String, payload: ByteArray = ByteArray(0)): ByteArray =
        ByteBuffer.allocate(8 + payload.size).putInt(8 + payload.size)
            .put(type.toByteArray()).put(payload).array()

    private class ReadOnlyChannel(
        private var data: ByteArray,
        private val readLimit: Int = Int.MAX_VALUE,
        private var replacement: ByteArray? = null
    ) : SeekableByteChannel {
        private var offset = 0
        private var open = true
        var bytesRead = 0

        override fun read(dst: ByteBuffer): Int {
            replacement?.let {
                data = it
                replacement = null
            }
            if (offset >= data.size) return -1
            val bytes = minOf(readLimit, dst.remaining(), data.size - offset)
            dst.put(data, offset, bytes)
            offset += bytes
            bytesRead += bytes
            return bytes
        }

        override fun size(): Long = data.size.toLong()
        override fun position(): Long = offset.toLong()
        override fun position(newPosition: Long): SeekableByteChannel = apply {
            offset = Math.toIntExact(newPosition)
        }
        override fun isOpen(): Boolean = open
        override fun close() {
            open = false
        }
        override fun write(src: ByteBuffer): Int = throw NonWritableChannelException()
        override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()
    }
}
