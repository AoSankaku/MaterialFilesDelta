/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoPlaybackStateTest {
    @Test
    fun durationAndCompletedEndpointSurviveNativeEndOfInput() {
        val state = VideoPlaybackState()

        assertEquals(12_345L, state.duration(12_345L))
        state.markCompleted(0L)

        assertTrue(state.isCompleted)
        assertEquals(12_345L, state.duration(0L))
        assertEquals(12_345L, state.clampPosition(Long.MAX_VALUE))
    }

    @Test
    fun pendingSeekIsClampedAndConsumedAfterNativeSeekSucceeds() {
        val state = VideoPlaybackState()
        state.duration(10_000L)
        state.markCompleted(0L)
        state.prepareSeek(Long.MAX_VALUE)

        assertEquals(10_000L, state.pendingSeekPositionMs)
        assertTrue(state.isCompleted)

        state.markPendingSeekApplied()

        assertNull(state.pendingSeekPositionMs)
        assertFalse(state.isCompleted)
    }

    @Test
    fun releasePreservesPendingTargetInsteadOfSamplingUnseekedNativePosition() {
        val state = VideoPlaybackState()
        state.duration(10_000L)
        state.markCompleted(0L)
        state.prepareSeek(6_500L)

        val position = state.positionForRelease(currentPositionMs = 0L, reportedDurationMs = 0L)

        assertEquals(6_500L, position)
        assertEquals(6_500L, state.pendingSeekPositionMs)
        assertTrue(state.isCompleted)
    }

    @Test
    fun bindingNewSourceClearsDurationAndPendingPlaybackState() {
        val state = VideoPlaybackState()
        state.duration(10_000L)
        state.markCompleted(10_000L)
        state.prepareSeek(2_000L)

        state.resetForNewSource()

        assertEquals(0L, state.duration(0L))
        assertFalse(state.isCompleted)
        assertNull(state.pendingSeekPositionMs)
    }

    @Test
    fun playbackRateIsClampedAndSnappedToSliderStep() {
        assertEquals(VideoPlaybackRate.MIN, VideoPlaybackRate.normalize(0f), 0.0001f)
        assertEquals(1f, VideoPlaybackRate.normalize(0.99f), 0.0001f)
        assertEquals(1.05f, VideoPlaybackRate.normalize(1.03f), 0.0001f)
        assertEquals(VideoPlaybackRate.MAX, VideoPlaybackRate.normalize(4f), 0.0001f)
    }
}
