/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.image

import android.os.Handler

/** Advances images on one main-thread timer, with at most one pending advance. */
internal class ImageAutoScrollController(
    private val handler: Handler,
    private val advance: () -> Boolean,
    private val onRunningChanged: () -> Unit = {}
) {
    var intervalSeconds: Int = DEFAULT_INTERVAL_SECONDS
        private set

    var isRunning: Boolean = false
        private set

    private val advanceRunnable = Runnable {
        if (!isRunning) return@Runnable
        if (!advance()) {
            stop()
        } else {
            // The pager selection callback may have reset the interval while advance ran.
            resetInterval()
        }
    }

    fun start(intervalSeconds: Int) {
        require(intervalSeconds in MIN_INTERVAL_SECONDS..MAX_INTERVAL_SECONDS) {
            "Interval must be between $MIN_INTERVAL_SECONDS and $MAX_INTERVAL_SECONDS seconds"
        }
        this.intervalSeconds = intervalSeconds
        if (!isRunning) {
            isRunning = true
            onRunningChanged()
        }
        resetInterval()
    }

    fun stop() {
        handler.removeCallbacks(advanceRunnable)
        if (!isRunning) return
        isRunning = false
        onRunningChanged()
    }

    /** Starts a full interval after a manually selected page. */
    fun resetInterval() {
        if (!isRunning) return
        handler.removeCallbacks(advanceRunnable)
        handler.postDelayed(advanceRunnable, intervalSeconds * MILLIS_PER_SECOND)
    }

    companion object {
        const val DEFAULT_INTERVAL_SECONDS = 5
        private const val MIN_INTERVAL_SECONDS = 1
        private const val MAX_INTERVAL_SECONDS = 3600
        private const val MILLIS_PER_SECOND = 1000L

        fun parseIntervalSeconds(value: String): Int? = value.trim().toIntOrNull()
            ?.takeIf { it in MIN_INTERVAL_SECONDS..MAX_INTERVAL_SECONDS }
    }
}
