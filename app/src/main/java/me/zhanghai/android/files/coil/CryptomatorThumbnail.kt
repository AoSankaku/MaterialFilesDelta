/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.coil

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import coil.request.CachePolicy
import coil.request.ImageRequest
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.cryptomator.AvifBitmapDecoder
import me.zhanghai.android.files.cryptomator.isCryptomatorContentPath
import me.zhanghai.android.files.provider.common.newInputStream
import java.io.IOException
import java.io.InputStream
import java.io.ByteArrayOutputStream

internal const val MAX_CRYPTOMATOR_THUMBNAIL_BYTES = 8 * 1024 * 1024
private const val MAX_IMAGE_SIDE = 16_384
private const val MAX_IMAGE_PIXELS = 40_000_000L

internal val cryptomatorThumbnailMimeTypes = setOf("image/jpeg", "image/png", "image/webp", "image/avif")
private val thumbnailSlots = Semaphore(2)

/** Cryptomator plaintext thumbnails are only held in memory for the current request. */
fun ImageRequest.Builder.disableCryptomatorThumbnailCaching(path: Path): ImageRequest.Builder =
    apply {
        if (path.isCryptomatorContentPath) {
            memoryCachePolicy(CachePolicy.DISABLED)
            diskCachePolicy(CachePolicy.DISABLED)
        }
    }

/** Decode a small still-image thumbnail without asking Coil to cache the plaintext source. */
suspend fun decodeCryptomatorThumbnail(
    path: Path,
    targetWidth: Int,
    targetHeight: Int,
    mimeType: String? = null
): Bitmap? = thumbnailSlots.withPermit {
    withContext(Dispatchers.IO) {
        decodeCryptomatorThumbnailOnIo(path, targetWidth, targetHeight, mimeType)
    }
}

private fun decodeCryptomatorThumbnailOnIo(
    path: Path,
    targetWidth: Int,
    targetHeight: Int,
    mimeType: String?
): Bitmap? {
    if (targetWidth !in 1..512 || targetHeight !in 1..384) return null

    val encodedImage = try {
        path.newInputStream().use { it.readBounded(MAX_CRYPTOMATOR_THUMBNAIL_BYTES) }
    } catch (_: IOException) {
        return null
    } catch (_: OutOfMemoryError) {
        return null
    }
    encodedImage ?: return null

    try {
        return decodeEncodedCryptomatorThumbnail(encodedImage, targetWidth, targetHeight, mimeType)
    } finally {
        encodedImage.fill(0)
    }
}

/** The caller retains ownership of [encodedImage] and must wipe it after decoding. */
internal fun decodeEncodedCryptomatorThumbnail(
    encodedImage: ByteArray,
    targetWidth: Int,
    targetHeight: Int,
    expectedMimeType: String? = null
): Bitmap? {
    if (encodedImage.size > MAX_CRYPTOMATOR_THUMBNAIL_BYTES || targetWidth !in 1..512 ||
        targetHeight !in 1..384) return null
    try {
        val isAvif = AvifBitmapDecoder.hasAvifBrand(encodedImage)
        val expectedType = expectedMimeType?.substringBefore(';')?.trim()
        val isExpectedAvif = expectedType.equals("image/avif", ignoreCase = true)
        if (isAvif || isExpectedAvif) {
            return AvifBitmapDecoder.decode(encodedImage, targetWidth, targetHeight).bitmap
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(encodedImage, 0, encodedImage.size, bounds)
        val mimeType = bounds.outMimeType ?: expectedType ?: return null
        if (mimeType !in cryptomatorThumbnailMimeTypes) return null
        if (mimeType == "image/webp" && encodedImage.isAnimatedWebp()) return null

        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width !in 1..MAX_IMAGE_SIDE || height !in 1..MAX_IMAGE_SIDE ||
            width.toLong() * height > MAX_IMAGE_PIXELS) {
            return null
        }

        var sampleSize = 1
        while ((width + sampleSize - 1) / sampleSize > targetWidth ||
            (height + sampleSize - 1) / sampleSize > targetHeight) {
            sampleSize *= 2
        }
        val bitmap = BitmapFactory.decodeByteArray(
            encodedImage, 0, encodedImage.size,
            BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inScaled = false
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        ) ?: return null
        if (bitmap.width > targetWidth || bitmap.height > targetHeight ||
            bitmap.width.toLong() * bitmap.height > targetWidth.toLong() * targetHeight) {
            bitmap.recycle()
            return null
        }
        return bitmap
    } catch (_: IOException) {
        return null
    } catch (_: RuntimeException) {
        return null
    } catch (_: OutOfMemoryError) {
        return null
    } catch (_: LinkageError) {
        return null
    }
}

private fun InputStream.readBounded(maxBytes: Int): ByteArray? {
    val buffer = ByteArray(64 * 1024)
    val output = WipingByteArrayOutputStream()
    try {
        while (true) {
            // Read at most one byte past the limit when the listed size is stale or unknown.
            val read = read(buffer, 0, minOf(buffer.size, maxBytes - output.size() + 1))
            if (read < 0) break
            if (read == 0) {
                val nextByte = read()
                if (nextByte < 0) break
                if (output.size() >= maxBytes) return null
                output.write(nextByte)
            } else {
                if (read > maxBytes - output.size()) return null
                output.write(buffer, 0, read)
            }
        }
        return output.toByteArray()
    } finally {
        buffer.fill(0)
        output.wipe()
    }
}

private class WipingByteArrayOutputStream : ByteArrayOutputStream(8192) {
    fun wipe() { buf.fill(0) }
}

private fun ByteArray.isAnimatedWebp(): Boolean {
    if (size < 12 || !regionMatchesAscii(0, "RIFF") || !regionMatchesAscii(8, "WEBP")) {
        return true
    }
    val riffSize = readLittleEndianInt(4).toLong() + 8
    if (riffSize < 12 || riffSize > size) return true
    var offset = 12
    while (offset + 8 <= riffSize) {
        val chunkSize = readLittleEndianInt(offset + 4).toLong()
        if (chunkSize < 0 || offset + 8 + chunkSize > riffSize) return true
        if (regionMatchesAscii(offset, "ANIM") || regionMatchesAscii(offset, "ANMF")) {
            return true
        }
        if (regionMatchesAscii(offset, "VP8X") && chunkSize > 0 &&
            this[offset + 8].toInt() and 0x02 != 0) {
            return true
        }
        offset += 8 + chunkSize.toInt() + (chunkSize.toInt() and 1)
    }
    return offset.toLong() != riffSize
}

private fun ByteArray.readLittleEndianInt(offset: Int): Int =
    (this[offset].toInt() and 0xFF) or
        ((this[offset + 1].toInt() and 0xFF) shl 8) or
        ((this[offset + 2].toInt() and 0xFF) shl 16) or
        ((this[offset + 3].toInt() and 0xFF) shl 24)

private fun ByteArray.regionMatchesAscii(offset: Int, value: String): Boolean =
    offset >= 0 && offset + value.length <= size && value.indices.all { index ->
        this[offset + index].toInt().toChar() == value[index]
    }
