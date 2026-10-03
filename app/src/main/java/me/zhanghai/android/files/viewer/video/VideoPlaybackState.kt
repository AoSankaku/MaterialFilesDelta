/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.video

import kotlin.math.roundToInt

/** State that must survive a libVLC decoder being released and reopened. */
internal class VideoPlaybackState {
    var durationMs: Long = 0
        private set

    var isCompleted: Boolean = false
        private set

    var pendingSeekPositionMs: Long? = null
        private set

    fun duration(reportedDurationMs: Long): Long {
        if (reportedDurationMs > 0) durationMs = reportedDurationMs
        return durationMs
    }

    fun markCompleted(reportedDurationMs: Long) {
        duration(reportedDurationMs)
        isCompleted = durationMs > 0
    }

    fun clampPosition(positionMs: Long): Long =
        positionMs.coerceAtLeast(0).let { if (durationMs > 0) it.coerceAtMost(durationMs) else it }

    fun positionForRelease(currentPositionMs: Long, reportedDurationMs: Long): Long {
        val length = duration(reportedDurationMs)
        val position = pendingSeekPositionMs ?: if (isCompleted && length > 0) length else currentPositionMs
        return clampPosition(position)
    }

    fun prepareSeek(positionMs: Long) {
        pendingSeekPositionMs = clampPosition(positionMs)
    }

    fun markPendingSeekApplied() {
        pendingSeekPositionMs = null
        isCompleted = false
    }

    fun resetForNewSource() {
        durationMs = 0
        isCompleted = false
        pendingSeekPositionMs = null
    }
}

/** Playback speeds supported by the video controls. */
internal object VideoPlaybackRate {
    const val MIN = 0.25f
    const val MAX = 3f
    const val STEP = 0.05f
    const val DEFAULT = 1f

    fun normalize(value: Float): Float {
        val clamped = value.coerceIn(MIN, MAX)
        val stepIndex = ((clamped - MIN) / STEP).roundToInt()
        return (MIN + stepIndex * STEP).coerceIn(MIN, MAX)
    }
}
