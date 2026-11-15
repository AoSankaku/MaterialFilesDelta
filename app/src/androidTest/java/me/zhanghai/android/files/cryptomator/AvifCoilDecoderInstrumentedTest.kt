package me.zhanghai.android.files.cryptomator

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.test.InstrumentationTestCase
import coil.Coil
import coil.ImageLoader
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.size.Scale
import coil.size.Size
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.runBlocking
import me.zhanghai.android.files.coil.decodeEncodedCryptomatorThumbnail

class AvifCoilDecoderInstrumentedTest : InstrumentationTestCase() {
    fun testReported6464SquareImageUsesASmallerOrdinaryPreview() = runBlocking {
        val encoded = instrumentation.context.assets.open("square-6464x6464.avif").use { it.readBytes() }
        val loader = Coil.imageLoader(instrumentation.targetContext).newBuilder().build()
        var bitmap: Bitmap? = null
        try {
            val result = execute(loader, encoded, Size.ORIGINAL)
            bitmap = result.drawable.asBitmap()
            assertTrue(result.isSampled)
            assertTrue(bitmap.width <= 2048 && bitmap.height <= 2048)
            assertGreenPixel(bitmap)
        } finally {
            bitmap?.takeUnless { it.isRecycled }?.recycle()
            encoded.fill(0)
            loader.shutdown()
        }
    }

    fun testCoilPreviewThumbnailSamplingAndMalformedAvif() = runBlocking {
        val context = instrumentation.targetContext
        val encoded = instrumentation.context.assets.open("image.avif").use { it.readBytes() }
        val loader = Coil.imageLoader(context).newBuilder().build()
        val decodedBitmaps = mutableListOf<Bitmap>()
        try {
            val preview = execute(loader, encoded, Size.ORIGINAL)
            val previewBitmap = preview.drawable.asBitmap().also(decodedBitmaps::add)
            assertFalse("original-size AVIF preview should not be sampled", preview.isSampled)
            assertGreenPixel(previewBitmap)

            val fit = execute(loader, encoded, Size(8, 8), Scale.FIT)
            val fitBitmap = fit.drawable.asBitmap().also(decodedBitmaps::add)
            assertTrue("requested FIT bounds were exceeded", fitBitmap.width <= 8 && fitBitmap.height <= 8)
            assertTrue("FIT decode should be sampled", fit.isSampled)
            assertGreenPixel(fitBitmap)

            val fill = execute(loader, encoded, Size(8, 8), Scale.FILL)
            val fillBitmap = fill.drawable.asBitmap().also(decodedBitmaps::add)
            assertTrue("FILL output must cover the requested size", fillBitmap.width >= 8 && fillBitmap.height >= 8)
            assertTrue("FILL should preserve the source aspect ratio", fillBitmap.width.toFloat() / fillBitmap.height > 1.4f)
            assertTrue(fill.isSampled)

            val thumbnailInput = encoded.copyOf()
            val thumbnail = try {
                decodeEncodedCryptomatorThumbnail(thumbnailInput, 16, 12, "image/avif")
            } finally {
                thumbnailInput.fill(0)
            }
            assertNotNull("AVIF vault thumbnail should decode", thumbnail)
            thumbnail!!.also(decodedBitmaps::add)
            assertTrue(thumbnail.width <= 16 && thumbnail.height <= 12)
            assertGreenPixel(thumbnail)

            val malformedResult = loader.execute(
                ImageRequest.Builder(context)
                    .data(ByteBuffer.wrap(malformedAvif()))
                    .size(Size(8, 8))
                    .build()
            )
            assertTrue("malformed AVIF should return a Coil error", malformedResult is ErrorResult)
            assertTrue("malformed AVIF should fail during decoding",
                (malformedResult as ErrorResult).throwable is IOException)
        } finally {
            decodedBitmaps.forEach { if (!it.isRecycled) it.recycle() }
            encoded.fill(0)
            loader.shutdown()
        }
    }

    private suspend fun execute(
        loader: ImageLoader,
        encoded: ByteArray,
        size: Size,
        scale: Scale = Scale.FIT
    ): SuccessResult {
        val context = instrumentation.targetContext
        val result = loader.execute(
            ImageRequest.Builder(context)
                .data(ByteBuffer.wrap(encoded))
                .size(size)
                .scale(scale)
                .allowHardware(false)
                .build()
        )
        assertTrue("AVIF request failed: $result", result is SuccessResult)
        return result as SuccessResult
    }

    private fun android.graphics.drawable.Drawable.asBitmap(): Bitmap =
        (this as BitmapDrawable).bitmap

    private fun assertGreenPixel(bitmap: Bitmap) {
        val actual = bitmap.getPixel(0, 0)
        val expected = Color.rgb(20, 170, 40)
        assertTrue("AVIF pixel differs from the green fixture",
            kotlin.math.abs(Color.red(actual) - Color.red(expected)) < 30 &&
                kotlin.math.abs(Color.green(actual) - Color.green(expected)) < 30 &&
                kotlin.math.abs(Color.blue(actual) - Color.blue(expected)) < 30)
    }

    private fun malformedAvif(): ByteArray = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN)
        .putInt(20).put("ftyp".toByteArray(Charsets.US_ASCII))
        .put("avif".toByteArray(Charsets.US_ASCII)).putInt(0)
        .put("mif1".toByteArray(Charsets.US_ASCII)).array()
}
