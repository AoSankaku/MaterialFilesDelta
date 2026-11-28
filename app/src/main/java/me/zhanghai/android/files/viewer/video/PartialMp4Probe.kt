/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.video

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.util.Locale
import java8.nio.channels.SeekableByteChannel
import java8.nio.file.Path
import java8.nio.file.StandardOpenOption
import me.zhanghai.android.files.provider.common.newByteChannel
import me.zhanghai.android.files.provider.linux.isLinuxPath

internal data class PartialMp4Info(
    val size: Long,
    val hasMoov: Boolean,
    val isTruncated: Boolean,
    val isFragmented: Boolean = false,
    val hasMediaData: Boolean = false,
    val hasFinalFragmentIndex: Boolean = false
)

/** Recognizes MP4 from its file type box and checks which top-level boxes have arrived. */
internal object PartialMp4Probe {
    private const val SHORT_HEADER_BYTES = 8
    private const val EXTENDED_HEADER_BYTES = 16
    private const val MAX_FILE_TYPE_BYTES = 4096
    private const val MAX_BOXES = 128
    private const val MAX_MOVIE_CHILDREN = 32
    private const val FRAGMENT_INDEX_FOOTER_BYTES = 16

    private val fileType = fourCc("ftyp")
    private val movie = fourCc("moov")
    private val movieExtends = fourCc("mvex")
    private val fragment = fourCc("moof")
    private val mediaData = fourCc("mdat")
    private val fragmentIndex = fourCc("mfra")
    private val fragmentIndexOffset = fourCc("mfro")
    private val uuid = fourCc("uuid")
    private val paddingTypes = codes("free", "skip", "wide", "uuid")
    private val mp4Brands = codes(
        "isom", "iso2", "iso3", "iso4", "iso5", "iso6", "iso7", "iso8", "iso9",
        "mp41", "mp42", "avc1", "av01", "dash", "cmfc", "cmfs", "M4V ", "MSNV", "F4V "
    )
    private val nonVideoBrands = codes(
        "avif", "avis", "avio", "MA1A", "MA1B", "mif1", "mif2", "msf1", "miaf",
        "avci", "avcs", "heic", "heix", "hevc", "hevx", "heim", "heis", "hevm", "hevs",
        "jp2 ", "jpx ", "jpm ", "jxl ", "jpeg", "M4A ", "M4B ", "M4P ", "F4A ", "F4B "
    )
    private val downloadExtensions = setOf(
        "part", "partial", "crdownload", "download", "opdownload", "filepart", "downloading",
        "tmp", "temp", "!qb", "!ut", "bc!", "ut!"
    )

    fun isDownloadName(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase(Locale.ROOT) in downloadExtensions

    fun inspect(path: Path): PartialMp4Info? = if (path.isLinuxPath) {
        inspectLocal(path)
    } else {
        path.newByteChannel(StandardOpenOption.READ).use { inspect(it) }
    }

    private fun inspectLocal(path: Path): PartialMp4Info? = try {
        // The local file provider queues MediaScanner work when its channels open and close.
        // Open a read-only descriptor directly, without blocking on a replaced FIFO.
        val flags = OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC
        val descriptor = Os.open(path.toAbsolutePath().toString(), flags, 0)
        try {
            val stat = Os.fstat(descriptor)
            if (OsConstants.S_ISREG(stat.st_mode)) {
                inspect(stat.st_size) { offset, buffer -> Os.pread(descriptor, buffer, offset) }
            } else null
        } finally {
            Os.close(descriptor)
        }
    } catch (error: ErrnoException) {
        throw IOException(error)
    }

    // The caller owns the channel. Only headers and the bounded file type payload are read.
    fun inspect(channel: SeekableByteChannel): PartialMp4Info? =
        inspect(channel.size()) { offset, buffer ->
            channel.position(offset)
            channel.read(buffer)
        }

    private fun interface PositionalReader {
        fun read(offset: Long, buffer: ByteBuffer): Int
    }

    private fun inspect(size: Long, reader: PositionalReader): PartialMp4Info? {
        val buffer = ByteBuffer.allocate(MAX_FILE_TYPE_BYTES)
        var offset = 0L
        var hasFileType = false
        var hasMoov = false
        var isTruncated = false
        var isFragmented = false
        var hasMediaData = false
        var hasFinalFragmentIndex = false
        var boxesRead = 0
        while (offset < size && boxesRead < MAX_BOXES) {
            val available = size - offset
            val header = readBoxHeader(reader, offset, size, buffer)
            if (header == null) {
                isTruncated = true
                break
            }
            val type = header.type
            if (!hasFileType && type != fileType && type !in paddingTypes) return null
            if (type == fragment) isFragmented = true
            val boxSize = header.size
            if (boxSize == null) {
                isTruncated = true
                break
            }
            if (boxSize < header.bytes) break
            if (type == mediaData && minOf(boxSize, available) > header.bytes) hasMediaData = true
            if (boxSize > available) {
                isTruncated = true
                break
            }
            if (type == fileType) {
                if (hasFileType || header.extendsToEnd ||
                    !readFileType(reader, offset + header.bytes, boxSize - header.bytes, buffer)
                ) break
                hasFileType = true
            } else if (type == movie) {
                // A movie box contains child boxes, each of which has at least a short header.
                if (boxSize - header.bytes < SHORT_HEADER_BYTES) break
                hasMoov = true
                if (!isFragmented) {
                    isFragmented = hasMovieExtends(
                        reader, offset + header.bytes, offset + boxSize, buffer
                    )
                }
            } else if (type == fragmentIndex && !header.extendsToEnd &&
                boxSize - header.bytes >= SHORT_HEADER_BYTES
            ) {
                isFragmented = true
                hasFinalFragmentIndex = true
            }
            offset += boxSize
            ++boxesRead
        }
        // A bounded scan or a malformed tail can still prove the index is available.
        if (!hasFileType || (!hasMoov && !isTruncated && offset < size)) return null
        if (isFragmented && !hasFinalFragmentIndex && boxesRead == MAX_BOXES && offset < size) {
            hasFinalFragmentIndex = hasFragmentIndexAtEnd(reader, size, offset, buffer)
        }
        return PartialMp4Info(size, hasMoov, isTruncated, isFragmented, hasMediaData, hasFinalFragmentIndex)
    }

    private data class BoxHeader(
        val type: Int, val bytes: Int, val size: Long?, val extendsToEnd: Boolean
    )

    private fun readBoxHeader(
        reader: PositionalReader, offset: Long, end: Long, buffer: ByteBuffer
    ): BoxHeader? {
        val available = end - offset
        if (available < SHORT_HEADER_BYTES || !readAt(reader, offset, SHORT_HEADER_BYTES, buffer)) {
            return null
        }
        val shortSize = buffer.int.toLong() and 0xffffffffL
        val type = buffer.int
        val baseBytes = if (shortSize == 1L) EXTENDED_HEADER_BYTES else SHORT_HEADER_BYTES
        val size = when (shortSize) {
            0L -> available
            1L -> if (available >= EXTENDED_HEADER_BYTES &&
                readAt(reader, offset + SHORT_HEADER_BYTES, Long.SIZE_BYTES, buffer)
            ) buffer.long else null
            else -> shortSize
        }
        val bytes = baseBytes + if (type == uuid) 16 else 0
        return BoxHeader(type, bytes, size, extendsToEnd = shortSize == 0L)
    }

    private fun hasMovieExtends(
        reader: PositionalReader, start: Long, end: Long, buffer: ByteBuffer
    ): Boolean {
        var offset = start
        repeat(MAX_MOVIE_CHILDREN) {
            val header = readBoxHeader(reader, offset, end, buffer) ?: return false
            val size = header.size ?: return false
            if (header.extendsToEnd || size < header.bytes || size > end - offset) return false
            if (header.type == movieExtends) return size - header.bytes >= SHORT_HEADER_BYTES
            offset += size
        }
        return false
    }

    private fun hasFragmentIndexAtEnd(
        reader: PositionalReader, end: Long, afterScannedBoxes: Long, buffer: ByteBuffer
    ): Boolean {
        val footer = end - FRAGMENT_INDEX_FOOTER_BYTES
        if (footer < afterScannedBoxes || !readAt(reader, footer, FRAGMENT_INDEX_FOOTER_BYTES, buffer)) {
            return false
        }
        // mfro is the final child of mfra and gives the size of its enclosing box.
        if (buffer.int != FRAGMENT_INDEX_FOOTER_BYTES || buffer.int != fragmentIndexOffset ||
            buffer.int != 0
        ) return false
        val indexSize = buffer.int.toLong() and 0xffffffffL
        val indexOffset = end - indexSize
        if (indexOffset < afterScannedBoxes) return false
        val header = readBoxHeader(reader, indexOffset, footer, buffer) ?: return false
        return header.type == fragmentIndex && !header.extendsToEnd && header.size == indexSize &&
            indexSize >= header.bytes + FRAGMENT_INDEX_FOOTER_BYTES
    }

    private fun readFileType(
        reader: PositionalReader, offset: Long, bytes: Long, buffer: ByteBuffer
    ): Boolean {
        if (bytes !in 8L..MAX_FILE_TYPE_BYTES.toLong() || bytes % Int.SIZE_BYTES != 0L ||
            !readAt(reader, offset, bytes.toInt(), buffer)
        ) return false
        val majorBrand = buffer.int
        buffer.int // Minor version.
        if (!isBrand(majorBrand) || majorBrand in nonVideoBrands) return false
        var recognized = majorBrand in mp4Brands
        while (buffer.hasRemaining()) {
            val brand = buffer.int
            if (!isBrand(brand) || brand in nonVideoBrands) return false
            recognized = recognized || brand in mp4Brands
        }
        return recognized
    }

    private fun readAt(
        reader: PositionalReader, offset: Long, bytes: Int, buffer: ByteBuffer
    ): Boolean {
        buffer.clear()
        buffer.limit(bytes)
        while (buffer.hasRemaining()) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            if (reader.read(offset + buffer.position(), buffer) <= 0) return false
        }
        buffer.flip()
        return true
    }

    private fun codes(vararg values: String): Set<Int> =
        values.mapTo(mutableSetOf(), ::fourCc)

    private fun isBrand(code: Int): Boolean =
        (code ushr 24) in 32..126 && (code ushr 16 and 255) in 32..126 &&
            (code ushr 8 and 255) in 32..126 && (code and 255) in 32..126

    private fun fourCc(value: String): Int =
        value.fold(0) { code, char -> (code shl 8) or char.code }
}
