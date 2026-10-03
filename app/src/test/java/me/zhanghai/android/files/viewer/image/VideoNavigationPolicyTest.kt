package me.zhanghai.android.files.viewer.image

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoNavigationPolicyTest {
    @Test
    fun findsThePreviousAndNextVideoAcrossImages() {
        val videos = listOf(false, true, false, false, true, false, true)
        val isVideo: (Int) -> Boolean = videos::get

        assertEquals(1, VideoNavigationPolicy.findPosition(videos.size, 4, -1, isVideo))
        assertEquals(6, VideoNavigationPolicy.findPosition(videos.size, 4, 1, isVideo))
    }

    @Test
    fun returnsNoNeighborAtTheEndsOrForInvalidDirection() {
        val videos = listOf(true, false, true)
        val isVideo: (Int) -> Boolean = videos::get

        assertNull(VideoNavigationPolicy.findPosition(videos.size, 0, -1, isVideo))
        assertNull(VideoNavigationPolicy.findPosition(videos.size, 2, 1, isVideo))
        assertNull(VideoNavigationPolicy.findPosition(videos.size, 1, 0, isVideo))
    }
}
