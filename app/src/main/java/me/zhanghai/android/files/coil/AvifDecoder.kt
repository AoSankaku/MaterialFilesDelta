/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.coil

import androidx.core.graphics.drawable.toDrawable
import coil.ImageLoader
import coil.decode.DecodeResult
import coil.decode.Decoder
import coil.fetch.SourceResult
import coil.request.Options
import coil.size.Scale
import coil.size.pxOrElse
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import me.zhanghai.android.files.cryptomator.AvifBitmapDecoder
import okio.BufferedSource

private const val MAX_AVIF_SNIFF_BYTES = 4096

/** Coil decoder for bounded, still-image AVIF decoding through the shared libavif bridge. */
internal class AvifCoilDecoder(
    private val result: SourceResult,
    private val options: Options
) : Decoder {
    override suspend fun decode(): DecodeResult {
        val encodedImage = readBoundedAvifSource(result.source.source())
        val ownedBitmap = AtomicReference<Bitmap?>()
        try {
            val maxWidth = options.size.width.pxOrElse { AvifBitmapDecoder.MAX_OUTPUT_DIMENSION }
                .coerceIn(1, AvifBitmapDecoder.MAX_OUTPUT_DIMENSION)
            val maxHeight = options.size.height.pxOrElse { AvifBitmapDecoder.MAX_OUTPUT_DIMENSION }
                .coerceIn(1, AvifBitmapDecoder.MAX_OUTPUT_DIMENSION)
            val decoded = runInterruptible(Dispatchers.IO) {
                AvifBitmapDecoder.decodePreview(
                    encodedImage, maxWidth, maxHeight, options.scale == Scale.FILL
                ).also { ownedBitmap.set(it.bitmap) }
            }
            currentCoroutineContext().ensureActive()
            val output = DecodeResult(
                drawable = decoded.bitmap.toDrawable(options.context.resources),
                isSampled = decoded.isSampled
            )
            ownedBitmap.set(null)
            return output
        } finally {
            ownedBitmap.getAndSet(null)?.let {
                if (!it.isRecycled) {
                    if (it.isMutable) it.eraseColor(android.graphics.Color.TRANSPARENT)
                    it.recycle()
                }
            }
            encodedImage.fill(0)
        }
    }

    class Factory : Decoder.Factory {
        override fun create(result: SourceResult, options: Options, imageLoader: ImageLoader): Decoder? {
            if (!isAvifSource(result.source.source(), result.mimeType)) return null
            return AvifCoilDecoder(result, options)
        }
    }
}

/** Inspect a bounded prefix through an Okio peek so decoder selection does not consume the source. */
internal fun isAvifSource(source: BufferedSource, mimeType: String?): Boolean {
    if (mimeType?.substringBefore(';')?.trim()?.equals("image/avif", ignoreCase = true) == true) {
        return true
    }
    val peek = source.peek()
    peek.request(MAX_AVIF_SNIFF_BYTES.toLong())
    val prefix = peek.readByteArray(minOf(peek.buffer.size, MAX_AVIF_SNIFF_BYTES.toLong()))
    return try {
        AvifBitmapDecoder.hasAvifBrand(prefix)
    } finally {
        prefix.fill(0)
    }
}

private fun readBoundedAvifSource(source: BufferedSource): ByteArray {
    val output = WipingAvifByteArrayOutputStream()
    val buffer = ByteArray(8192)
    try {
        while (true) {
            val count = source.read(buffer, 0, minOf(buffer.size, AvifBitmapDecoder.MAX_ENCODED_BYTES + 1 - output.size()))
            if (count < 0) break
            output.write(buffer, 0, count)
            if (output.size() > AvifBitmapDecoder.MAX_ENCODED_BYTES) {
                throw IOException("AVIF image exceeds the encoded size limit")
            }
        }
        if (output.size() == 0) throw IOException("Missing AVIF image data")
        return output.toByteArray()
    } finally {
        buffer.fill(0)
        output.wipe()
    }
}

private class WipingAvifByteArrayOutputStream : ByteArrayOutputStream(8192) {
    fun wipe() { buf.fill(0) }
}
