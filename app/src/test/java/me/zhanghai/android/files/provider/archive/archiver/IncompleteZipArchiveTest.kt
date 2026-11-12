package me.zhanghai.android.files.provider.archive.archiver

import android.app.Application
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.util.Random
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java8.nio.channels.SeekableByteChannel
import org.apache.commons.compress.archivers.zip.Zip64Mode
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class IncompleteZipArchiveTest {
    @Test
    fun readsCompleteLocalEntriesWithoutCentralDirectoryAndClosesInput() {
        val archive = zip(StoredEntry("one.txt", "first".toByteArray()))
        val input = TrackingInputStream(withoutCentralDirectory(archive))

        val entries = IncompleteZipArchive.readEntries(input, Charsets.UTF_8)

        assertEquals(listOf("one.txt"), entries.map { it.name })
        assertTrue(input.closed)
    }

    @Test
    fun keepsEarlierStoredEntryWhenLastPayloadIsTruncated() {
        val bytes = twoEntryZip(ZipEntry.STORED)
        val truncated = bytes.copyOf(localDataOffset(bytes, "last.bin") + 32)

        val entries = IncompleteZipArchive.readEntries(
            TrackingInputStream(truncated), Charsets.UTF_8
        )

        assertEquals(listOf("first.txt"), entries.map { it.name })
    }

    @Test
    fun keepsEarlierDeflatedEntryWhenLastPayloadIsTruncated() {
        val bytes = twoEntryZip(ZipEntry.DEFLATED)
        val truncated = bytes.copyOf(localDataOffset(bytes, "last.bin") + 32)

        val entries = IncompleteZipArchive.readEntries(
            TrackingInputStream(truncated), Charsets.UTF_8
        )

        assertEquals(listOf("first.txt"), entries.map { it.name })
    }

    @Test
    fun keepsEarlierEntryWhenNextLocalHeaderIsTruncated() {
        val bytes = twoEntryZip(ZipEntry.DEFLATED)
        val truncated = bytes.copyOf(localHeaderOffset(bytes, "last.bin") + 8)

        val entries = IncompleteZipArchive.readEntries(
            TrackingInputStream(truncated), Charsets.UTF_8
        )

        assertEquals(listOf("first.txt"), entries.map { it.name })
    }

    @Test
    fun rejectsCorruptCrcAndAnArchiveWithNoCompleteEntries() {
        val bytes = zip(StoredEntry("file.bin", "payload".toByteArray()))
        val corrupt = bytes.copyOf().also {
            val offset = localDataOffset(it, "file.bin")
            it[offset] = (it[offset].toInt() xor 1).toByte()
        }
        assertThrows(IOException::class.java) {
            IncompleteZipArchive.readEntries(TrackingInputStream(corrupt), Charsets.UTF_8)
        }

        val truncatedFirst = bytes.copyOf(localDataOffset(bytes, "file.bin") + 2)
        assertThrows(IOException::class.java) {
            IncompleteZipArchive.readEntries(
                TrackingInputStream(truncatedFirst), Charsets.UTF_8
            )
        }
    }

    @Test
    fun streamsRequestedEntryAfterDrainingEarlierEntriesAndOwnsInput() {
        val expected = "requested contents".toByteArray()
        val bytes = zip(
            StoredEntry("earlier.txt", "skip me".toByteArray()),
            StoredEntry("requested.txt", expected)
        )
        val input = TrackingInputStream(bytes)

        val stream = IncompleteZipArchive.newInputStream(
            input, Charsets.UTF_8, "requested.txt"
        )

        assertNotNull(stream)
        stream!!.use { assertArrayEquals(expected, it.readBytes()) }
        assertTrue(input.closed)
    }

    @Test
    fun closesInputWhenRequestedEntryIsMissingAndValidatesTargetCrc() {
        val missingInput = TrackingInputStream(zip(StoredEntry("present.txt", byteArrayOf(1))))
        assertNull(IncompleteZipArchive.newInputStream(
            missingInput, Charsets.UTF_8, "missing.txt"
        ))
        assertTrue(missingInput.closed)

        val bytes = zip(StoredEntry("file.txt", "payload".toByteArray()))
        val corrupt = bytes.copyOf().also {
            val offset = localDataOffset(it, "file.txt")
            it[offset] = (it[offset].toInt() xor 1).toByte()
        }
        val input = TrackingInputStream(corrupt)
        val stream = IncompleteZipArchive.newInputStream(input, Charsets.UTF_8, "file.txt")!!
        assertThrows(IOException::class.java) { stream.readBytes() }
        stream.close()
        assertTrue(input.closed)
    }

    @Test
    fun enforcesPerEntryAndSharedExpansionLimitsWhenOpeningEntries() {
        val entryLimitedInput = TrackingInputStream(
            zip(StoredEntry("target.txt", "payload".toByteArray()))
        )
        val entryLimited = IncompleteZipArchive.newInputStream(
            entryLimitedInput, Charsets.UTF_8, "target.txt", maxExpandedSize = 4
        )!!
        assertThrows(IOException::class.java) { entryLimited.readBytes() }
        assertTrue(entryLimitedInput.closed)

        val sharedInput = TrackingInputStream(
            zip(
                StoredEntry("skipped.txt", "123456".toByteArray()),
                StoredEntry("target.txt", "abcdef".toByteArray())
            )
        )
        val sharedBudgetStream = IncompleteZipArchive.newInputStream(
            sharedInput, Charsets.UTF_8, "target.txt", expansionBudget = ArchiveExpansionBudget(10)
        )!!
        assertThrows(IOException::class.java) { sharedBudgetStream.readBytes() }
        assertTrue(sharedInput.closed)
    }

    @Test
    fun rejectsOversizedDeclaredEntryAndOverlongNameBeforeReadingContents() {
        val oversized = storedEntryHeader(
            "large.bin", ArchiveLimits.MAX_ENTRY_EXPANDED_SIZE + 1
        )
        assertThrows(IOException::class.java) {
            IncompleteZipArchive.readEntries(TrackingInputStream(oversized), Charsets.UTF_8)
        }

        val overlongName = "x".repeat(ArchiveLimits.MAX_ENTRY_NAME_BYTES + 1)
        val overlong = zip(StoredEntry(overlongName, ByteArray(0)))
        assertThrows(IOException::class.java) {
            IncompleteZipArchive.readEntries(TrackingInputStream(overlong), Charsets.UTF_8)
        }
    }

    @Test
    fun propagatesInterruptionAndNonEofReadFailures() {
        val bytes = zip(StoredEntry("file.txt", ByteArray(256) { it.toByte() }))
        val failAt = localDataOffset(bytes, "file.txt") + 12
        val interrupted = InterruptedIOException("cancelled")
        assertSame(interrupted, assertThrows(InterruptedIOException::class.java) {
            IncompleteZipArchive.readEntries(
                FailingInputStream(bytes, failAt, interrupted), Charsets.UTF_8
            )
        })

        val failure = IOException("read failed")
        assertSame(failure, assertThrows(IOException::class.java) {
            IncompleteZipArchive.readEntries(
                FailingInputStream(bytes, failAt, failure), Charsets.UTF_8
            )
        })
    }

    @Test
    fun detectsIncompleteZipAndPreservesChannelPosition() {
        val archive = zip(StoredEntry("file.txt", "payload".toByteArray()))
        val incomplete = withoutCentralDirectory(archive)
        val channel = MemoryChannel(incomplete)
        channel.position(3)

        assertTrue(IncompleteZipArchive.isIncomplete(channel))
        assertEquals(3L, channel.position())
        channel.close()
    }

    @Test
    fun recognizesCompleteZipWithMaximumCommentAndIgnoresNonZipInput() {
        val complete = zip(StoredEntry("file.txt", byteArrayOf(1)), comment = "x".repeat(65_535))
        val channel = MemoryChannel(complete)
        channel.position(5)

        assertFalse(IncompleteZipArchive.isIncomplete(channel))
        assertEquals(5L, channel.position())
        channel.close()

        val nonZip = MemoryChannel("not a zip".toByteArray())
        assertFalse(IncompleteZipArchive.isIncomplete(nonZip))
        nonZip.close()
    }

    @Test
    fun detectsOuterZipAsIncompleteWhenStoredPayloadContainsCompleteZip() {
        val inner = zip(StoredEntry("inside.txt", "inside".toByteArray()))
        val outer = withoutCentralDirectory(
            zip(
                StoredEntry("first.txt", "first".toByteArray()),
                StoredEntry("nested.zip", inner)
            )
        )
        val channel = MemoryChannel(outer)

        assertTrue(IncompleteZipArchive.isIncomplete(channel))

        channel.close()
    }

    @Test
    fun recognizesCompletedZip64ArchiveAsComplete() {
        val bytes = ByteArrayOutputStream().also { buffer ->
            ZipArchiveOutputStream(buffer).use { output ->
                output.setUseZip64(Zip64Mode.Always)
                output.putArchiveEntry(ZipArchiveEntry("file.txt"))
                output.write("zip64".toByteArray())
                output.closeArchiveEntry()
            }
        }.toByteArray()
        val channel = MemoryChannel(bytes)

        assertFalse(IncompleteZipArchive.isIncomplete(channel))

        channel.close()
    }

    @Test
    fun positivelyRecognizesCompleteZipAndRestoresChannelPosition() {
        val complete = MemoryChannel(zip(StoredEntry("file.txt", byteArrayOf(1))))
        complete.position(7)
        assertTrue(IncompleteZipArchive.isComplete(complete))
        assertEquals(7L, complete.position())
        complete.close()

        val dataDescriptor = MemoryChannel(twoEntryZip(ZipEntry.DEFLATED))
        assertTrue(IncompleteZipArchive.isComplete(dataDescriptor))
        dataDescriptor.close()

        val empty = MemoryChannel(ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).close()
        }.toByteArray())
        empty.position(2)
        assertTrue(IncompleteZipArchive.isComplete(empty))
        assertEquals(2L, empty.position())
        empty.close()

        val zip64 = MemoryChannel(ByteArrayOutputStream().also { buffer ->
            ZipArchiveOutputStream(buffer).use { output ->
                output.setUseZip64(Zip64Mode.Always)
                output.putArchiveEntry(ZipArchiveEntry("file.txt"))
                output.write("zip64".toByteArray())
                output.closeArchiveEntry()
            }
        }.toByteArray())
        zip64.position(4)
        assertTrue(IncompleteZipArchive.isComplete(zip64))
        assertEquals(4L, zip64.position())
        zip64.close()
    }

    @Test
    fun rejectsNonZipTruncatedAndEmbeddedEndRecordsAsComplete() {
        val nonZip = MemoryChannel("not a zip".toByteArray())
        nonZip.position(2)
        assertFalse(IncompleteZipArchive.isComplete(nonZip))
        assertEquals(2L, nonZip.position())
        nonZip.close()

        val complete = zip(StoredEntry("file.txt", "payload".toByteArray()))
        val truncated = MemoryChannel(withoutCentralDirectory(complete))
        truncated.position(3)
        assertFalse(IncompleteZipArchive.isComplete(truncated))
        assertEquals(3L, truncated.position())
        truncated.close()

        val inner = zip(StoredEntry("inside.txt", "inside".toByteArray()))
        val outer = withoutCentralDirectory(
            zip(StoredEntry("first.txt", "first".toByteArray()), StoredEntry("nested.zip", inner))
        )
        val embeddedEndRecord = MemoryChannel(outer)
        embeddedEndRecord.position(5)
        assertFalse(IncompleteZipArchive.isComplete(embeddedEndRecord))
        assertEquals(5L, embeddedEndRecord.position())
        embeddedEndRecord.close()
    }

    @Test
    fun rejectsCentralSignaturesWithoutCompleteRecordsOrMatchingCounts() {
        val signatureOnlyCentralDirectory = ByteArray(30).also { bytes ->
            bytes.writeUInt32(0, 0x04034b50)
            bytes.writeUInt32(4, 0x02014b50)
            bytes.writeUInt32(8, 0x06054b50)
            bytes.writeUInt16(16, 1)
            bytes.writeUInt16(18, 1)
            bytes.writeUInt32(20, 4)
            bytes.writeUInt32(24, 4)
        }
        assertFalse(IncompleteZipArchive.isComplete(MemoryChannel(signatureOnlyCentralDirectory)))

        val complete = zip(StoredEntry("file.txt", "payload".toByteArray()))
        val endRecordOffset = endRecordOffset(complete)
        val wrongCount = complete.copyOf().also { bytes ->
            bytes.writeUInt16(endRecordOffset + 10, 2)
        }
        assertFalse(IncompleteZipArchive.isComplete(MemoryChannel(wrongCount)))

        val badNameLength = complete.copyOf().also { bytes ->
            val directoryOffset = bytes.readUInt32(endRecordOffset + 16).toInt()
            bytes.writeUInt16(directoryOffset + 28, ArchiveLimits.MAX_ENTRY_NAME_BYTES + 1)
        }
        assertFalse(IncompleteZipArchive.isComplete(MemoryChannel(badNameLength)))
    }

    @Test
    @Config(sdk = [23])
    fun supportsUtf8OnAndroid23AndClosesInputForUnsupportedCharset() {
        val bytes = withoutCentralDirectory(
            zip(StoredEntry("file.txt", "contents".toByteArray()))
        )
        val utf8Input = TrackingInputStream(bytes)
        assertEquals(
            listOf("file.txt"),
            IncompleteZipArchive.readEntries(utf8Input, Charsets.UTF_8).map { it.name }
        )
        assertTrue(utf8Input.closed)

        val customCharsetInput = TrackingInputStream(bytes)
        assertThrows(IOException::class.java) {
            IncompleteZipArchive.readEntries(customCharsetInput, Charsets.ISO_8859_1)
        }
        assertTrue(customCharsetInput.closed)
    }

    private data class StoredEntry(val name: String, val contents: ByteArray)

    private fun zip(vararg entries: StoredEntry, comment: String? = null): ByteArray =
        ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { output ->
                comment?.let(output::setComment)
                for (entry in entries) {
                    val zipEntry = ZipEntry(entry.name).apply {
                        method = ZipEntry.STORED
                        size = entry.contents.size.toLong()
                        compressedSize = entry.contents.size.toLong()
                        crc = CRC32().apply { update(entry.contents) }.value
                    }
                    output.putNextEntry(zipEntry)
                    output.write(entry.contents)
                    output.closeEntry()
                }
            }
        }.toByteArray()

    private fun storedEntryHeader(name: String, size: Long): ByteArray {
        val encodedName = name.toByteArray(Charsets.UTF_8)
        return ByteArray(30 + encodedName.size).also { bytes ->
            bytes.writeUInt32(0, 0x04034b50)
            bytes.writeUInt16(4, 20)
            bytes.writeUInt16(8, ZipEntry.STORED)
            bytes.writeUInt32(18, size)
            bytes.writeUInt32(22, size)
            bytes.writeUInt16(26, encodedName.size)
            encodedName.copyInto(bytes, 30)
        }
    }

    private fun twoEntryZip(method: Int): ByteArray {
        val first = "first entry".toByteArray()
        val last = ByteArray(512).also { Random(0).nextBytes(it) }
        fun zipEntry(name: String, contents: ByteArray) = ZipEntry(name).apply {
            this.method = method
            if (method == ZipEntry.STORED) {
                size = contents.size.toLong()
                compressedSize = size
                crc = CRC32().apply { update(contents) }.value
            }
        }
        return ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { output ->
                output.putNextEntry(zipEntry("first.txt", first))
                output.write(first)
                output.closeEntry()
                output.putNextEntry(zipEntry("last.bin", last))
                output.write(last)
                output.closeEntry()
            }
        }.toByteArray()
    }

    private fun withoutCentralDirectory(bytes: ByteArray): ByteArray =
        bytes.copyOf(centralDirectoryOffset(bytes))

    private fun centralDirectoryOffset(bytes: ByteArray): Int {
        return bytes.readUInt32(endRecordOffset(bytes) + 16).toInt()
    }

    private fun endRecordOffset(bytes: ByteArray): Int {
        for (offset in bytes.size - 22 downTo maxOf(0, bytes.size - 22 - 65_535)) {
            if (bytes.matchesSignature(offset, 0x50, 0x4b, 0x05, 0x06)) return offset
        }
        throw AssertionError("ZIP end record not found")
    }

    private fun localHeaderOffset(bytes: ByteArray, name: String): Int {
        val encodedName = name.toByteArray(Charsets.UTF_8)
        for (offset in 0..bytes.size - 30) {
            if (!bytes.matchesSignature(offset, 0x50, 0x4b, 0x03, 0x04)) continue
            val nameLength = bytes.readUInt16(offset + 26)
            if (nameLength == encodedName.size &&
                bytes.copyOfRange(offset + 30, offset + 30 + nameLength).contentEquals(encodedName)
            ) {
                return offset
            }
        }
        throw AssertionError("ZIP local header for $name not found")
    }

    private fun localDataOffset(bytes: ByteArray, name: String): Int {
        val offset = localHeaderOffset(bytes, name)
        return offset + 30 + bytes.readUInt16(offset + 26) + bytes.readUInt16(offset + 28)
    }

    private fun ByteArray.matchesSignature(offset: Int, vararg bytes: Int): Boolean =
        offset >= 0 && offset + bytes.size <= size && bytes.indices.all {
            this[offset + it].toInt() and 0xff == bytes[it]
        }

    private fun ByteArray.readUInt16(offset: Int): Int =
        (this[offset].toInt() and 0xff) or ((this[offset + 1].toInt() and 0xff) shl 8)

    private fun ByteArray.readUInt32(offset: Int): Long =
        (readUInt16(offset).toLong()) or (readUInt16(offset + 2).toLong() shl 16)

    private fun ByteArray.writeUInt16(offset: Int, value: Int) {
        this[offset] = value.toByte()
        this[offset + 1] = (value ushr 8).toByte()
    }

    private fun ByteArray.writeUInt32(offset: Int, value: Long) {
        writeUInt16(offset, value.toInt())
        writeUInt16(offset + 2, (value ushr 16).toInt())
    }

    private class TrackingInputStream(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        var closed = false
            private set

        override fun close() {
            closed = true
            super.close()
        }
    }

    private class FailingInputStream(
        private val bytes: ByteArray,
        private val failAt: Int,
        private val failure: IOException
    ) : InputStream() {
        private var position = 0

        override fun read(): Int {
            if (position >= failAt) throw failure
            return bytes[position++].toInt() and 0xff
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position >= failAt) throw failure
            val count = minOf(length, 7, failAt - position)
            bytes.copyInto(buffer, offset, position, position + count)
            position += count
            return count
        }
    }

    private class MemoryChannel(bytes: ByteArray) : SeekableByteChannel {
        private val channel = SeekableInMemoryByteChannel(bytes)

        override fun read(dst: ByteBuffer): Int = channel.read(dst)

        override fun write(src: ByteBuffer): Int = channel.write(src)

        override fun position(): Long = channel.position()

        override fun position(newPosition: Long): MemoryChannel {
            channel.position(newPosition)
            return this
        }

        override fun size(): Long = channel.size()

        override fun truncate(size: Long): MemoryChannel {
            channel.truncate(size)
            return this
        }

        override fun isOpen(): Boolean = channel.isOpen

        override fun close() = channel.close()
    }
}
