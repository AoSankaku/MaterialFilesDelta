/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import java.util.ArrayDeque
import kotlin.math.ceil

/** Estimates the remaining time for the currently active scan or transfer phase. */
internal class SyncTimeEstimator {
    private enum class Phase { INITIAL_SCAN, FINAL_SCAN, TRANSFER }
    private enum class Metric { BYTES, ENTRIES }

    private data class Sample(val timeMillis: Long, val completed: Long)

    private data class SampleKey(
        val phase: Phase,
        val metric: Metric,
        val totalEntries: Long,
        val totalBytes: Long
    )

    private val samples = ArrayDeque<Sample>()
    private var key: SampleKey? = null
    private var lastTimeMillis: Long? = null
    private var lastCompletedEntries: Long? = null
    private var lastCompletedBytes: Long? = null

    /** Returns null during discovery, when totals are unavailable, and during rate warm-up. */
    fun updateScan(progress: SyncScanProgress, nowMillis: Long): Long? {
        if (progress.stage != SyncScanStage.CHECKING) {
            reset()
            return null
        }
        val totalEntries = progress.totalEntries?.takeIf { it >= 0 }?.toLong()
        val totalBytes = progress.totalBytes?.takeIf { it >= 0 }
        if (totalEntries == null || totalBytes == null) {
            reset()
            return null
        }

        val completedEntries = progress.completedEntries.coerceAtLeast(0).toLong().coerceAtMost(totalEntries)
        val completedBytes = progress.checkedBytes.coerceAtLeast(0).coerceAtMost(totalBytes)
        val entriesRemaining = totalEntries - completedEntries
        val bytesRemaining = totalBytes - completedBytes
        if (progress.finished) {
            reset()
            return if (entriesRemaining == 0L && bytesRemaining == 0L) 0L else null
        }
        if (entriesRemaining == 0L && bytesRemaining == 0L) return null

        val phase = if (progress.finalCheck) Phase.FINAL_SCAN else Phase.INITIAL_SCAN
        val (metric, completed, remaining) = when {
            bytesRemaining > 0L -> Triple(Metric.BYTES, completedBytes, bytesRemaining)
            entriesRemaining > 0L -> Triple(Metric.ENTRIES, completedEntries, entriesRemaining)
            else -> return null
        }
        return estimate(SampleKey(phase, metric, totalEntries, totalBytes), completed, remaining,
            completedEntries, completedBytes, nowMillis)
    }

    /** Returns null for unknown totals (negative values or both totals zero) and during rate warm-up. */
    fun updateTransfer(
        completed: Int,
        total: Int,
        bytes: Long,
        totalBytes: Long,
        nowMillis: Long
    ): Long? {
        if (total < 0 || totalBytes < 0L || (total == 0 && totalBytes == 0L)) {
            reset()
            return null
        }
        val totalEntries = total.toLong()
        val totalBytesKnown = totalBytes
        val completedEntries = completed.coerceAtLeast(0).toLong().coerceAtMost(totalEntries)
        val completedBytes = bytes.coerceAtLeast(0).coerceAtMost(totalBytesKnown)
        val entriesRemaining = totalEntries - completedEntries
        val bytesRemaining = totalBytesKnown - completedBytes
        if (entriesRemaining == 0L && bytesRemaining == 0L) {
            reset()
            return 0L
        }

        val (metric, metricCompleted, remaining) = when {
            bytesRemaining > 0L -> Triple(Metric.BYTES, completedBytes, bytesRemaining)
            entriesRemaining > 0L -> Triple(Metric.ENTRIES, completedEntries, entriesRemaining)
            else -> return null
        }
        return estimate(SampleKey(Phase.TRANSFER, metric, totalEntries, totalBytesKnown),
            metricCompleted, remaining, completedEntries, completedBytes, nowMillis)
    }

    fun reset() {
        samples.clear()
        key = null
        lastTimeMillis = null
        lastCompletedEntries = null
        lastCompletedBytes = null
    }

    private fun estimate(
        sampleKey: SampleKey,
        completed: Long,
        remaining: Long,
        completedEntries: Long,
        completedBytes: Long,
        nowMillis: Long
    ): Long? {
        if (key != sampleKey) {
            reset()
            key = sampleKey
        } else {
            val previousTime = lastTimeMillis
            val previousCompletedEntries = lastCompletedEntries
            val previousCompletedBytes = lastCompletedBytes
            if ((previousTime != null && nowMillis < previousTime) ||
                (previousCompletedEntries != null && completedEntries < previousCompletedEntries) ||
                (previousCompletedBytes != null && completedBytes < previousCompletedBytes)) {
                reset()
                key = sampleKey
            }
        }

        if (samples.peekLast()?.timeMillis == nowMillis) {
            samples.removeLast()
        }
        samples.addLast(Sample(nowMillis, completed))
        lastTimeMillis = nowMillis
        lastCompletedEntries = completedEntries
        lastCompletedBytes = completedBytes

        // Keep the last point before the window as an honest baseline for a long callback gap.
        while (samples.size > 2) {
            val second = samples.elementAt(1)
            val age = safeElapsed(second.timeMillis, nowMillis) ?: break
            if (age <= SAMPLE_WINDOW_MILLIS) break
            samples.removeFirst()
        }
        while (samples.size > MAX_SAMPLES) samples.removeFirst()

        val first = samples.peekFirst() ?: return null
        val latest = samples.peekLast() ?: return null
        val elapsedMillis = safeElapsed(first.timeMillis, latest.timeMillis) ?: return null
        if (elapsedMillis < MIN_OBSERVATION_MILLIS) return null
        val completedDelta = latest.completed - first.completed
        if (completedDelta <= 0L) return null

        val estimate = remaining.toDouble() * elapsedMillis.toDouble() / completedDelta.toDouble()
        if (!estimate.isFinite() || estimate < 0.0) return null
        val roundedUp = ceil(estimate)
        // Long.MAX_VALUE rounds to 2^63 as a Double. Reject that boundary conservatively.
        if (!roundedUp.isFinite() || roundedUp >= Long.MAX_VALUE.toDouble()) return null
        return roundedUp.toLong()
    }

    private fun safeElapsed(start: Long, end: Long): Long? {
        if (end < start) return null
        if (start < 0L && end > Long.MAX_VALUE + start) return null
        return end - start
    }

    private companion object {
        const val SAMPLE_WINDOW_MILLIS = 20_000L
        const val MIN_OBSERVATION_MILLIS = 2_000L
        const val MAX_SAMPLES = 128
    }
}
