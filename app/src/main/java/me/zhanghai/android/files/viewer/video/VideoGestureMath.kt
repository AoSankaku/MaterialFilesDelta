/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.video

import kotlin.math.abs
import kotlin.math.roundToInt

/** Pure gesture math shared by the video surface and its unit tests. */
internal object VideoGestureMath {
    enum class Gesture { UNDECIDED, PINCH, PAN, SEEK, BRIGHTNESS, VOLUME, PAGER, IGNORED }

    fun isPagerEdge(x: Float, width: Float, edgeSize: Float, zoomed: Boolean): Boolean =
        !zoomed && width > 0f && edgeSize > 0f && (x <= edgeSize || x >= width - edgeSize)

    fun classify(
        startX: Float,
        startY: Float,
        deltaX: Float,
        deltaY: Float,
        width: Float,
        height: Float,
        touchSlop: Float,
        zoomed: Boolean,
        pagerEdgeSize: Float = 0f
    ): Gesture {
        if (zoomed) return Gesture.PAN
        if (isPagerEdge(startX, width, pagerEdgeSize, zoomed = false)) return Gesture.PAGER
        if (maxOf(abs(deltaX), abs(deltaY)) < touchSlop) return Gesture.UNDECIDED
        if (abs(deltaX) > abs(deltaY)) return Gesture.SEEK
        if (startY !in (height * 0.15f)..(height * 0.85f)) return Gesture.IGNORED
        return if (startX < width / 2f) Gesture.BRIGHTNESS else Gesture.VOLUME
    }

    /** A full-width drag seeks by 80 seconds, then clamps to the media bounds. */
    fun seekTarget(positionMs: Long, deltaX: Float, width: Float, durationMs: Long): Long {
        if (durationMs <= 0) return positionMs.coerceAtLeast(0)
        val position = positionMs.coerceIn(0, durationMs)
        if (width <= 0f) return position
        val deltaMs = (deltaX * SEEK_MS_PER_SCREEN / width).toLong()
        return addBounded(position, deltaMs, durationMs)
    }

    fun doubleTapTarget(positionMs: Long, forward: Boolean, durationMs: Long): Long {
        if (durationMs <= 0) return positionMs.coerceAtLeast(0)
        val position = positionMs.coerceIn(0, durationMs)
        return addBounded(position, if (forward) DOUBLE_TAP_SEEK_MS else -DOUBLE_TAP_SEEK_MS, durationMs)
    }

    fun levelTarget(startLevel: Int, deltaY: Float, height: Float, maximum: Int): Int {
        if (height <= 0f || maximum <= 0) return startLevel.coerceIn(0, maximum.coerceAtLeast(0))
        val delta = (-deltaY / height * maximum).roundToInt()
        return (startLevel + delta).coerceIn(0, maximum)
    }

    fun brightnessTarget(start: Float, deltaY: Float, height: Float): Float {
        if (height <= 0f) return start.coerceIn(0f, 1f)
        return (start - deltaY / height).coerceIn(0f, 1f)
    }

    private fun addBounded(position: Long, delta: Long, duration: Long): Long = when {
        delta >= 0 && delta >= duration - position -> duration
        delta < 0 && delta <= -position -> 0
        else -> position + delta
    }

    private const val SEEK_MS_PER_SCREEN = 80_000f
    private const val DOUBLE_TAP_SEEK_MS = 10_000L
}
