/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.cryptomator

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.test.InstrumentationTestCase
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java8.nio.file.Paths
import kotlin.math.abs
import org.deltavault.core.RemoteStore

@Suppress("DEPRECATION")
class LargeVaultImagePreviewTest : InstrumentationTestCase() {
    fun testGalleryDecodesJpegBeyondOldLimit() {
        val image = fixture("image.jpg")
        // APP15 segments are skipped by the JPEG decoder. The actual image follows the padding.
        val segmentSize = 2 + 0xffff
        val segmentCount = OLD_LIMIT / segmentSize + 1
        val encoded = ByteArray(image.size + segmentCount * segmentSize)
        image.copyInto(encoded, endIndex = 2)
        var offset = 2
        repeat(segmentCount) {
            encoded[offset] = 0xff.toByte()
            encoded[offset + 1] = 0xef.toByte()
            encoded[offset + 2] = 0xff.toByte()
            encoded[offset + 3] = 0xff.toByte()
            offset += segmentSize
        }
        image.copyInto(encoded, destinationOffset = offset, startIndex = 2)
        assertPreview("large.jpg", encoded)
    }

    fun testGalleryDecodesAvifBeyondOldLimit() {
        val image = fixture("image.avif")
        // An ISO BMFF free box adds bytes without changing the existing AVIF item offsets.
        val boxSize = OLD_LIMIT
        val encoded = image.copyOf(image.size + boxSize)
        ByteBuffer.wrap(encoded, image.size, boxSize)
            .putInt(boxSize)
            .put(byteArrayOf('f'.code.toByte(), 'r'.code.toByte(), 'e'.code.toByte(), 'e'.code.toByte()))
        assertPreview("large.avif", encoded)
    }

    private fun fixture(name: String): ByteArray =
        instrumentation.context.assets.open(name).use { it.readBytes() }

    private fun assertPreview(filename: String, encoded: ByteArray) {
        assertTrue(encoded.size > OLD_LIMIT)
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(
            CryptomatorActivity.createIntent(
                context, Paths.get("/storage/emulated/0/Documents/large-vault-image-preview-test")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        instrumentation.waitForIdleSync()
        val baseline = CryptomatorNativePreviewTest.snapshot(activity)
        val source = TrackedImageReader(encoded)
        val completion = CountDownLatch(1)
        val bitmap = AtomicReference<Bitmap>()
        val failure = AtomicReference<Throwable>()
        var preview: SecureImagePreview? = null
        try {
            instrumentation.runOnMainSync {
                try {
                    preview = SecureImagePreview(activity, source, filename, {
                        bitmap.set(it)
                        completion.countDown()
                    }, {
                        failure.set(IOException("Isolated decoder rejected the image"))
                        completion.countDown()
                    })
                } catch (error: IOException) {
                    failure.set(error)
                    completion.countDown()
                }
            }
            assertTrue("Timed out waiting for the isolated decoder", completion.await(25, TimeUnit.SECONDS))
            failure.get()?.let { throw AssertionError("Failed to preview $filename", it) }
            val frame = checkNotNull(bitmap.get())
            val pixel = frame.getPixel(frame.width / 2, frame.height / 2)
            assertTrue(
                "Unexpected center pixel ${Integer.toHexString(pixel)}",
                abs(Color.red(pixel) - 20) < 30 && abs(Color.green(pixel) - 170) < 30 &&
                    abs(Color.blue(pixel) - 40) < 30
            )
            assertTrue("The decoder never read beyond the old size limit", source.farthestRead > OLD_LIMIT)
            assertTrue("The gallery received a frame before the reader closed", source.closed)
            assertEquals("Preview changed persisted app files", baseline, CryptomatorNativePreviewTest.snapshot(activity))
        } finally {
            instrumentation.runOnMainSync {
                preview?.close()
                bitmap.get()?.let(SecureImagePreview::wipe)
                activity.finish()
            }
            source.close()
        }
    }

    private class TrackedImageReader(private val encoded: ByteArray) : RemoteStore.Reader {
        @Volatile var farthestRead = 0L
            private set
        @Volatile var closed = false
            private set

        override fun size(): Long = encoded.size.toLong()

        @Synchronized
        override fun readFully(position: Long, destination: ByteArray, offset: Int, length: Int) {
            if (closed) throw IOException("Image reader is closed")
            RemoteStore.checkRange(size(), position, destination, offset, length)
            val start = Math.toIntExact(position)
            encoded.copyInto(destination, offset, start, start + length)
            farthestRead = maxOf(farthestRead, position + length)
        }

        @Synchronized
        override fun close() {
            if (closed) return
            encoded.fill(0)
            closed = true
        }
    }

    private companion object {
        const val OLD_LIMIT = 16 * 1024 * 1024
    }
}
