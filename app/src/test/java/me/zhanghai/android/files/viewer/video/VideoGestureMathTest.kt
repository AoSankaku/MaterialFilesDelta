package me.zhanghai.android.files.viewer.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoGestureMathTest {
    @Test
    fun classifiesSeekBrightnessAndVolumeByDominantDirectionAndSide() {
        assertEquals(
            VideoGestureMath.Gesture.SEEK,
            VideoGestureMath.classify(200f, 400f, 60f, 12f, 800f, 800f, 8f, zoomed = false)
        )
        assertEquals(
            VideoGestureMath.Gesture.BRIGHTNESS,
            VideoGestureMath.classify(100f, 400f, 3f, -50f, 800f, 800f, 8f, zoomed = false)
        )
        assertEquals(
            VideoGestureMath.Gesture.VOLUME,
            VideoGestureMath.classify(700f, 400f, 3f, 50f, 800f, 800f, 8f, zoomed = false)
        )
    }

    @Test
    fun zoomTakesPriorityAndVerticalEdgeSwipeIsIgnored() {
        assertEquals(
            VideoGestureMath.Gesture.PAN,
            VideoGestureMath.classify(100f, 20f, 0f, 80f, 800f, 800f, 8f, zoomed = true)
        )
        assertEquals(
            VideoGestureMath.Gesture.IGNORED,
            VideoGestureMath.classify(100f, 30f, 0f, 80f, 800f, 800f, 8f, zoomed = false)
        )
    }

    @Test
    fun normalZoomGalleryEdgesAreReservedFromAllPlayerGestures() {
        assertEquals(
            VideoGestureMath.Gesture.PAGER,
            VideoGestureMath.classify(12f, 400f, 90f, 0f, 800f, 800f, 8f, zoomed = false, pagerEdgeSize = 24f)
        )
        assertEquals(
            VideoGestureMath.Gesture.PAGER,
            VideoGestureMath.classify(790f, 400f, 0f, 90f, 800f, 800f, 8f, zoomed = false, pagerEdgeSize = 24f)
        )
        assertEquals(
            VideoGestureMath.Gesture.SEEK,
            VideoGestureMath.classify(30f, 400f, 90f, 0f, 800f, 800f, 8f, zoomed = false, pagerEdgeSize = 24f)
        )
        assertEquals(
            VideoGestureMath.Gesture.PAN,
            VideoGestureMath.classify(12f, 400f, 90f, 0f, 800f, 800f, 8f, zoomed = true, pagerEdgeSize = 24f)
        )
        assertTrue(VideoGestureMath.isPagerEdge(12f, 800f, 24f, zoomed = false))
        assertFalse(VideoGestureMath.isPagerEdge(12f, 800f, 24f, zoomed = true))
    }

    @Test
    fun swipeSeekScalesByWidthAndStaysWithinTheMedia() {
        assertEquals(140_000L, VideoGestureMath.seekTarget(100_000, 400f, 800f, 300_000))
        assertEquals(0L, VideoGestureMath.seekTarget(2_000, -800f, 800f, 300_000))
        assertEquals(300_000L, VideoGestureMath.seekTarget(290_000, 800f, 800f, 300_000))
        assertEquals(42L, VideoGestureMath.seekTarget(42, 100f, 0f, 300_000))
    }

    @Test
    fun doubleTapAndLevelChangesAreBounded() {
        assertEquals(0L, VideoGestureMath.doubleTapTarget(5_000, false, 90_000))
        assertEquals(90_000L, VideoGestureMath.doubleTapTarget(85_000, true, 90_000))
        assertEquals(0, VideoGestureMath.levelTarget(2, 900f, 800f, 10))
        assertEquals(10, VideoGestureMath.levelTarget(8, -900f, 800f, 10))
        assertEquals(1f, VideoGestureMath.brightnessTarget(0.5f, -900f, 800f), 0f)
        assertEquals(0f, VideoGestureMath.brightnessTarget(0.5f, 900f, 800f), 0f)
    }
}
