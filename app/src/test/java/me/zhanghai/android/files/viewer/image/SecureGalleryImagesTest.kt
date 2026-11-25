package me.zhanghai.android.files.viewer.image

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import java8.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class SecureGalleryImagesTest {
    @Test
    fun loadsCurrentThenBothNeighborsAndReusesDecodedPixelsAcrossSwipes() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val first = mock(Path::class.java)
            val second = mock(Path::class.java)
            val third = mock(Path::class.java)
            val fourth = mock(Path::class.java)
            val decoder = Decoder()
            val cache = SecureGalleryImages(decoder::load) {}

            cache.update(controller.get(), listOf(second, third, first))
            assertEquals(listOf(second), decoder.paths)
            val secondFrame = decoder.latest.complete()
            assertEquals(listOf(second, third), decoder.paths)
            val thirdFrame = decoder.latest.complete()
            assertEquals(listOf(second, third, first), decoder.paths)
            val firstFrame = decoder.latest.complete()

            cache.update(controller.get(), listOf(third, fourth, second))
            assertEquals(listOf(second, third, first, fourth), decoder.paths)
            assertSame(thirdFrame, cache.bitmap(third))
            assertSame(secondFrame, cache.bitmap(second))
            assertTrue(firstFrame.isRecycled)
            assertNull(cache.bitmap(first))
            val fourthFrame = decoder.latest.complete()

            cache.clear()
            assertTrue(secondFrame.isRecycled)
            assertTrue(thirdFrame.isRecycled)
            assertTrue(fourthFrame.isRecycled)
            assertTrue(decoder.requests.all { it.closed })
        }
    }

    @Test
    fun cancelsSpeculativeWorkForCurrentPageAndDiscardsResultsAfterClear() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val selected = mock(Path::class.java)
            val next = mock(Path::class.java)
            val other = mock(Path::class.java)
            val decoder = Decoder()
            val cache = SecureGalleryImages(decoder::load) {}

            cache.update(controller.get(), listOf(selected, next))
            val selectedFrame = decoder.latest.complete()
            val prefetched = decoder.latest
            cache.update(controller.get(), listOf(other, next))
            assertTrue(prefetched.closed)
            assertTrue(selectedFrame.isRecycled)
            assertTrue(prefetched.complete().isRecycled)
            assertNull(cache.bitmap(next))

            val inFlight = decoder.latest
            cache.clear()
            assertTrue(inFlight.closed)
            cache.update(controller.get(), listOf(other))
            assertFalse(decoder.latest.closed)
            assertTrue(inFlight.complete().isRecycled)
            assertNull(cache.bitmap(other))
            val fresh = decoder.latest.complete()
            assertSame(fresh, cache.bitmap(other))
            cache.clear()
            assertTrue(fresh.isRecycled)
        }
    }

    @Test
    fun refusesFramesThatExceedThePerImageBudget() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val selected = mock(Path::class.java)
            val next = mock(Path::class.java)
            val decoder = Decoder()
            val cache = SecureGalleryImages(decoder::load) {}

            cache.update(controller.get(), listOf(selected, next))
            val oversized = Bitmap.createBitmap(2049, 2048, Bitmap.Config.ARGB_8888)
            decoder.latest.complete(oversized)

            assertTrue(oversized.isRecycled)
            assertNull(cache.bitmap(selected))
            assertNotNull(cache.failure(selected))
            assertSame(next, decoder.latest.path)
            cache.clear()
        }
    }

    private class Decoder {
        val requests = mutableListOf<Request>()
        val latest: Request get() = requests.last()
        val paths: List<Path> get() = requests.map { it.path }

        fun load(
            @Suppress("UNUSED_PARAMETER") activity: Activity,
            path: Path,
            complete: (Bitmap) -> Unit,
            @Suppress("UNUSED_PARAMETER") fail: (Exception) -> Unit
        ): AutoCloseable = Request(path, complete).also { requests += it }
    }

    private class Request(val path: Path, private val complete: (Bitmap) -> Unit) : AutoCloseable {
        var closed = false
            private set

        fun complete(bitmap: Bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)): Bitmap =
            bitmap.also(complete)

        override fun close() {
            closed = true
        }
    }
}
