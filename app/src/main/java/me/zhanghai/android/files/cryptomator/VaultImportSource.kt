/* Copyright (c) 2026 Cryptomator vault integration contributors. */

package me.zhanghai.android.files.cryptomator

import android.content.ContentResolver
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.IOException
import java.io.InputStream
import java.util.Arrays
import org.deltavault.core.RemoteStore

/** Cancellable, bounded-memory source for one picker-selected content URI. */
internal class VaultImportSource(
    private val resolver: ContentResolver,
    private val uri: Uri,
    private val checkpoint: () -> Unit,
) : VaultMemoryResource, AutoCloseable {
    private val stateLock = Any()
    private val cancellation = CancellationSignal()
    private val countBuffer = ByteArray(COUNT_BUFFER_BYTES)
    @Volatile private var closed = false
    private var descriptor: AssetFileDescriptor? = null
    private var input: InputStream? = null
    private var reader: VaultInputSource? = null
    private var importedName: String? = null

    val name: String
        get() = importedName ?: throw IOException("Import source has not been prepared")

    fun prepare(): RemoteStore.Reader {
        try {
            ensureActive()
            val metadata = queryMetadata()
            importedName = metadata.first
            val metadataSize = metadata.second
            val first = openInput()
            val length = first.length ?: metadataSize
            val source = if (length != null) {
                validateLength(length)
                newReader(first.input, length)
            } else {
                val countedLength = countToEnd(first.input)
                release(first)
                ensureActive()
                val second = openInput()
                second.length?.let {
                    validateLength(it)
                    if (it != countedLength) throw IOException("Imported file changed while it was being read")
                }
                newReader(second.input, countedLength)
            }
            synchronized(stateLock) {
                if (closed) throw IOException("Import source is closed")
                reader = source
            }
            ensureActive()
            return source
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    override fun revoke() = close()

    override fun close() {
        val activeReader: VaultInputSource?
        val activeInput: InputStream?
        val activeDescriptor: AssetFileDescriptor?
        synchronized(stateLock) {
            if (closed) return
            closed = true
            activeReader = reader
            reader = null
            activeInput = input
            input = null
            activeDescriptor = descriptor
            descriptor = null
            descriptorStatSize = null
        }
        Arrays.fill(countBuffer, 0)
        try {
            cancellation.cancel()
        } catch (_: RuntimeException) {
            // Continue closing locally held resources even if a provider rejects cancellation.
        }
        try { activeReader?.close() } catch (_: Exception) { }
        try { activeInput?.close() } catch (_: Exception) { }
        try { activeDescriptor?.close() } catch (_: Exception) { }
    }

    private fun queryMetadata(): Pair<String, Long?> {
        ensureActive()
        val cursor = try {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
                cancellation,
            )
        } catch (e: Exception) {
            checkCheckpoint()
            throw e
        }
        try {
            checkpoint()
            ensureActive()
        } catch (e: Exception) {
            try { cursor?.close() } catch (_: Exception) { }
            throw e
        }
        if (cursor == null) throw IOException("Imported file metadata is unavailable")
        cursor.use {
            if (!it.moveToFirst()) throw IOException("Imported file metadata is unavailable")
            val nameIndex = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (nameIndex < 0 || it.isNull(nameIndex)) throw IOException("Imported file name is unavailable")
            val name = it.getString(nameIndex) ?: throw IOException("Imported file name is unavailable")
            val sizeIndex = it.getColumnIndex(OpenableColumns.SIZE)
            val size = if (sizeIndex < 0 || it.isNull(sizeIndex)) null else it.getLong(sizeIndex).takeIf { value -> value >= 0 }
            return name to size
        }
    }

    private data class OpenedInput(
        val descriptor: AssetFileDescriptor,
        val input: InputStream,
        val length: Long?,
    )

    private fun openInput(): OpenedInput {
        ensureActive()
        val openedDescriptor = try {
            resolver.openAssetFileDescriptor(uri, "r", cancellation)
        } catch (e: Exception) {
            checkCheckpoint()
            throw e
        } ?: throw IOException("Unable to open imported file")
        attachDescriptor(openedDescriptor)
        checkpoint()
        ensureActive()
        val descriptorLength = openedDescriptor.declaredLength.takeIf { it >= 0 }
        val start = openedDescriptor.startOffset
        if (start < 0) throw IOException("Imported file descriptor range is invalid")
        // ParcelFileDescriptor.statSize already rejects non-regular descriptors on Android.
        val statSize = try {
            openedDescriptor.parcelFileDescriptor.statSize.takeIf { it >= 0 }
        } catch (e: RuntimeException) {
            throw IOException("Unable to inspect imported file", e)
        }
        val discoveredLength = descriptorLength ?: statSize?.let { size ->
            if (start > size) throw IOException("Imported file descriptor range is invalid")
            size - start
        }
        if (statSize != null && start > statSize) throw IOException("Imported file descriptor range is invalid")
        discoveredLength?.let(::validateLength)
        synchronized(stateLock) {
            if (closed || descriptor !== openedDescriptor) throw IOException("Import source is closed")
            descriptorStatSize = statSize
        }
        checkpoint()
        ensureActive()
        val openedInput = if (discoveredLength != null && discoveredLength > Int.MAX_VALUE) {
            val rawInput = ParcelFileDescriptor.AutoCloseInputStream(openedDescriptor.parcelFileDescriptor)
            attachInput(rawInput)
            try {
                val rangedInput = LongAssetRangeInputStream(rawInput, start, discoveredLength, ::checkCheckpoint)
                replaceInput(rawInput, rangedInput)
                rangedInput
            } catch (e: Exception) {
                closeQuietly(rawInput)
                throw e
            }
        } else {
            openedDescriptor.createInputStream().also(::attachInput)
        }
        checkpoint()
        ensureActive()
        return OpenedInput(openedDescriptor, openedInput, discoveredLength)
    }

    private fun attachDescriptor(value: AssetFileDescriptor) {
        val accepted = synchronized(stateLock) {
            if (closed) false else {
                descriptor = value
                true
            }
        }
        if (!accepted) {
            closeQuietly(value)
            throw IOException("Import source is closed")
        }
    }

    private fun attachInput(value: InputStream) {
        val accepted = synchronized(stateLock) {
            if (closed) false else {
                input = value
                true
            }
        }
        if (!accepted) {
            closeQuietly(value)
            throw IOException("Import source is closed")
        }
    }

    private fun replaceInput(previous: InputStream, replacement: InputStream) {
        val accepted = synchronized(stateLock) {
            if (closed || input !== previous) false else {
                input = replacement
                true
            }
        }
        if (!accepted) {
            closeQuietly(replacement)
            throw IOException("Import source is closed")
        }
    }

    private fun countToEnd(source: InputStream): Long {
        var total = 0L
        var zeroReads = 0
        try {
            while (true) {
                checkCheckpoint()
                val count = try {
                    source.read(countBuffer)
                } finally {
                    Arrays.fill(countBuffer, 0)
                    checkCheckpoint()
                }
                if (count < 0) return total
                if (count == 0) {
                    if (++zeroReads > MAX_ZERO_READS) throw IOException("Imported file made no progress")
                    continue
                }
                zeroReads = 0
                if (count.toLong() > MAX_PLAINTEXT_BYTES - total) {
                    throw IOException("Imported file exceeds the 1 TiB limit")
                }
                total += count
            }
        } finally {
            Arrays.fill(countBuffer, 0)
        }
    }

    private fun release(opened: OpenedInput) {
        synchronized(stateLock) {
            if (input === opened.input) input = null
            if (descriptor === opened.descriptor) {
                descriptor = null
                descriptorStatSize = null
            }
        }
        closeQuietly(opened.input)
        closeQuietly(opened.descriptor)
    }

    private fun newReader(source: InputStream, length: Long): VaultInputSource =
        VaultInputSource(source, length, checkpoint = ::checkCheckpoint)

    /** AFD's ranged wrapper narrows declared lengths to Int on some Android releases. */
    private class LongAssetRangeInputStream(
        private val source: InputStream,
        startOffset: Long,
        private var remaining: Long,
        private val checkpoint: () -> Unit,
    ) : InputStream() {
        private val skipBuffer = ByteArray(COUNT_BUFFER_BYTES)
        @Volatile private var closed = false

        init {
            var skipped = 0L
            var zeroSkips = 0
            try {
                while (skipped < startOffset) {
                    checkpoint()
                    val count = source.skip(startOffset - skipped)
                    checkpoint()
                    if (count > 0) {
                        skipped += count
                        zeroSkips = 0
                        continue
                    }
                    val toRead = minOf(skipBuffer.size.toLong(), startOffset - skipped).toInt()
                    val read = try {
                        source.read(skipBuffer, 0, toRead)
                    } finally {
                        Arrays.fill(skipBuffer, 0)
                        checkpoint()
                    }
                    if (read < 0) throw IOException("Imported file descriptor range is truncated")
                    if (read == 0) {
                        if (++zeroSkips > MAX_ZERO_READS) throw IOException("Imported file made no progress")
                    } else {
                        skipped += read
                        zeroSkips = 0
                    }
                }
            } finally {
                Arrays.fill(skipBuffer, 0)
            }
        }

        override fun read(): Int {
            val one = ByteArray(1)
            return try {
                val count = read(one, 0, 1)
                if (count < 0) -1 else one[0].toInt() and 0xff
            } finally {
                Arrays.fill(one, 0)
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (closed) throw IOException("Import source is closed")
            if (offset < 0 || length < 0 || length > buffer.size - offset) throw IndexOutOfBoundsException()
            if (length == 0) return 0
            if (remaining == 0L) return -1
            checkpoint()
            val count = try {
                source.read(buffer, offset, minOf(remaining, length.toLong()).toInt())
            } finally {
                checkpoint()
            }
            if (count > 0) remaining -= count
            return count
        }

        override fun close() {
            if (closed) return
            closed = true
            Arrays.fill(skipBuffer, 0)
            closeQuietly(source)
        }

        private fun closeQuietly(value: AutoCloseable) {
            try { value.close() } catch (_: Exception) { }
        }
    }

    private fun checkCheckpoint() {
        ensureActive()
        val (activeDescriptor, expectedStatSize) = synchronized(stateLock) {
            descriptor to descriptorStatSize
        }
        if (activeDescriptor != null && expectedStatSize != null) {
            val currentSize = try {
                activeDescriptor.parcelFileDescriptor.statSize
            } catch (e: RuntimeException) {
                throw IOException("Imported file descriptor was closed", e)
            }
            if (currentSize != expectedStatSize) throw IOException("Imported file changed while it was being read")
        }
        checkpoint()
        ensureActive()
    }

    private var descriptorStatSize: Long? = null

    private fun validateLength(length: Long) {
        if (length < 0 || length > MAX_PLAINTEXT_BYTES) {
            throw IOException("Imported file exceeds the 1 TiB limit")
        }
    }

    private fun ensureActive() {
        if (closed) throw IOException("Import source is closed")
        if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
    }

    private fun closeQuietly(value: AutoCloseable) {
        try { value.close() } catch (_: Exception) { }
    }

    private companion object {
        const val COUNT_BUFFER_BYTES = 8 * 1024
        const val MAX_ZERO_READS = 64
        const val MAX_PLAINTEXT_BYTES = 1L shl 40
    }
}
