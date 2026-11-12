/*
 * Copyright (c) 2026 Material Files contributors.
 */

package me.zhanghai.android.files.provider.archive.archiver

import android.os.Build
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel as JavaSeekableByteChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.CRC32
import java8.nio.channels.SeekableByteChannel
import me.zhanghai.android.files.compat.toJavaSeekableByteChannel
import me.zhanghai.android.files.provider.common.UserActionRequiredException
import org.apache.commons.compress.archivers.zip.UnicodePathExtraField
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipFile

/** A suggested repair for names encoded with a legacy Japanese character set. */
data class ArchiveNameEncodingSuggestion(
    val charsetName: String,
    val originalName: String,
    val repairedName: String
)

/** Probes ZIP central-directory metadata without taking ownership of the supplied channel. */
internal object ZipFileNameEncodingDetector {
    private val japaneseCharset = Charset.forName("windows-31j")

    fun detect(
        channel: SeekableByteChannel,
        defaultCharset: Charset
    ): ArchiveNameEncodingSuggestion? {
        if (!shouldProbe(defaultCharset)) return null
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
        return detectZip(channel)
    }

    /** Best-effort probe for providers that may only support sequential reads. */
    fun detect(
        defaultCharset: Charset,
        openChannel: () -> SeekableByteChannel
    ): ArchiveNameEncodingSuggestion? {
        if (!shouldProbe(defaultCharset)) return null
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
        return try {
            openChannel().use { channel -> detect(channel, defaultCharset) }
        } catch (e: Throwable) {
            e.findPropagatedCause()?.let { throw it }
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedIOException("Interrupted while checking ZIP name encoding")
                    .apply { initCause(e) }
            }
            when (e) {
                is IOException, is UnsupportedOperationException -> null
                else -> throw e
            }
        }
    }

    private fun shouldProbe(defaultCharset: Charset): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && defaultCharset == Charsets.UTF_8

    private fun detectZip(
        channel: SeekableByteChannel
    ): ArchiveNameEncodingSuggestion? = try {
        val boundedChannel = ReadBudgetChannel(channel.toJavaSeekableByteChannel())
        // Commons Compress closes the channel it receives; the filesystem owns the original
        // channel, so shield its close here and let the caller's use block close it once.
        val closeShield = object : JavaSeekableByteChannel by boundedChannel {
            override fun close() = Unit
        }
        ZipFile.builder()
            .setSeekableByteChannel(closeShield)
            .setCharset(Charsets.ISO_8859_1)
            .setUseUnicodeExtraFields(false)
            .setIgnoreLocalFileHeader(true)
            .get()
            .use { zip -> inspect(zip, Charsets.UTF_8) }
    } catch (e: IOException) {
        e.findPropagatedCause()?.let { throw it }
        if (Thread.currentThread().isInterrupted) {
            throw InterruptedIOException("Interrupted while reading ZIP name metadata")
                .apply { initCause(e) }
        }
        // Truncated/incomplete ZIPs and formats unsupported by Commons Compress continue through
        // the existing reader without a speculative encoding choice.
        null
    }

    private fun inspect(zip: ZipFile, defaultCharset: Charset): ArchiveNameEncodingSuggestion? {
        var entryCount = 0
        var totalNameBytes = 0L
        var firstJapaneseName: Pair<String, String>? = null
        var containsOtherUtf8Name = false
        val utf8 = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val japanese = japaneseCharset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val japaneseEncoder = japaneseCharset.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)

        val entries = zip.entries
        while (entries.hasMoreElements()) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            val entry = entries.nextElement()
            val rawName = entry.rawName ?: return null
            val decodedDefaultName = String(rawName, defaultCharset)
            if (++entryCount > ArchiveLimits.MAX_ENTRY_COUNT ||
                rawName.size > ArchiveLimits.MAX_ENTRY_NAME_BYTES
            ) {
                return null
            }
            totalNameBytes += rawName.size
            if (totalNameBytes > ArchiveLimits.MAX_TOTAL_ENTRY_NAME_BYTES ||
                rawName.count { it == '/'.code.toByte() } + 1 > ArchiveLimits.MAX_PATH_DEPTH
            ) {
                return null
            }
            if (entry.generalPurposeBit.usesUTF8ForNames() ||
                hasValidUnicodeExtra(entry, rawName)
            ) {
                continue
            }
            val utf8Name = rawName.decodeOrNull(utf8)
            if (utf8Name != null) {
                if (!utf8Name.isAscii()) containsOtherUtf8Name = true
                continue
            }
            val japaneseName = rawName.decodeOrNull(japanese) ?: return null
            if (!rawName.roundTrips(japaneseName, japaneseEncoder)) return null
            if (japaneseName.containsJapaneseScript() && firstJapaneseName == null) {
                firstJapaneseName = decodedDefaultName to japaneseName
            }
        }
        if (containsOtherUtf8Name) return null
        val (originalName, repairedName) = firstJapaneseName ?: return null
        return ArchiveNameEncodingSuggestion(
            japaneseCharset.name(), originalName, repairedName
        )
    }

    private fun hasValidUnicodeExtra(entry: ZipArchiveEntry, rawName: ByteArray): Boolean {
        val extra = entry.getExtraField(UnicodePathExtraField.UPATH_ID)
            as? UnicodePathExtraField ?: return false
        val crc = CRC32().apply { update(rawName) }.value
        if (crc != extra.nameCRC32) return false
        return extra.unicodeName.decodeOrNull(
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
        ) != null
    }

    private fun ByteArray.decodeOrNull(decoder: java.nio.charset.CharsetDecoder): String? =
        try {
            decoder.reset().decode(ByteBuffer.wrap(this)).toString()
        } catch (_: CharacterCodingException) {
            null
        }

    private fun ByteArray.roundTrips(
        decoded: String,
        encoder: java.nio.charset.CharsetEncoder
    ): Boolean {
        return try {
            val encoded = encoder.reset().encode(java.nio.CharBuffer.wrap(decoded))
            if (encoded.remaining() != size) {
                false
            } else {
                indices.all { encoded.get(it) == this[it] }
            }
        } catch (_: CharacterCodingException) {
            false
        }
    }

    private fun String.isAscii(): Boolean = all { it.code < 0x80 }

    private fun String.containsJapaneseScript(): Boolean = any {
        it in '\u3040'..'\u30ff' || it in '\u3400'..'\u9fff'
    }

    private fun Throwable.findPropagatedCause(): Throwable? {
        val visited = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<Throwable, Boolean>()
        )
        var cause: Throwable? = this
        repeat(16) {
            val current = cause ?: return null
            if (!visited.add(current)) return null
            if (current is InterruptedIOException || current is UserActionRequiredException) {
                return current
            }
            cause = current.cause
        }
        return null
    }

    /** Bounds metadata-only parsing without consuming or closing the filesystem's channel. */
    private class ReadBudgetChannel(
        private val channel: JavaSeekableByteChannel
    ) : JavaSeekableByteChannel by channel {
        private var bytesRead = 0L

        override fun read(dst: ByteBuffer): Int {
            if (bytesRead >= MAX_BYTES) throw IOException("ZIP name metadata exceeds limit")
            val originalLimit = dst.limit()
            val allowed = minOf(dst.remaining().toLong(), MAX_BYTES - bytesRead).toInt()
            dst.limit(dst.position() + allowed)
            return try {
                channel.read(dst).also { if (it > 0) bytesRead += it }
            } finally {
                dst.limit(originalLimit)
            }
        }

        companion object {
            private const val MAX_BYTES = 16L * 1024 * 1024
        }
    }
}
