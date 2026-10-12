/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncTimeEstimatorTest {
    @Test fun byteRateProducesAnEstimateAfterTwoSecondsOfCombinedScanProgress() {
        val estimator = SyncTimeEstimator()
        assertNull(estimator.updateScan(scan(side = SyncSide.LEFT, bytes = 0), 1_000))
        assertEquals(2_000L, estimator.updateScan(scan(side = SyncSide.RIGHT, bytes = 1_000), 3_000))
    }

    @Test fun discoveryAndUnknownTotalsDoNotProduceAnEstimate() {
        val estimator = SyncTimeEstimator()
        assertNull(estimator.updateScan(SyncScanProgress(SyncScanStage.DISCOVERING, SyncSide.LEFT), 0))
        assertNull(estimator.updateScan(scan(totalBytes = null), 2_000))
        assertNull(estimator.updateScan(scan(), 4_000)) // Unknown totals reset the sample window.
        assertNull(estimator.updateScan(scan(bytes = 1_000), 5_000))
        assertEquals(667L, estimator.updateScan(scan(bytes = 1_500), 6_000))
    }

    @Test fun sideChangesDoNotResetTheCombinedScanEstimate() {
        val estimator = SyncTimeEstimator()
        assertNull(estimator.updateScan(scan(side = SyncSide.LEFT, bytes = 0), 10_000))
        assertEquals(2_000L, estimator.updateScan(scan(side = SyncSide.RIGHT, bytes = 1_000), 12_000))
    }

    @Test fun scanTransferAndFinalCheckUseSeparateRateWindows() {
        val estimator = SyncTimeEstimator()
        assertNull(estimator.updateScan(scan(bytes = 0), 0))
        assertEquals(2_000L, estimator.updateScan(scan(bytes = 1_000), 2_000))

        assertNull(estimator.updateTransfer(completed = 0, total = 2, bytes = 0, totalBytes = 2_000, nowMillis = 3_000))
        assertEquals(2_000L, estimator.updateTransfer(completed = 0, total = 2, bytes = 1_000,
            totalBytes = 2_000, nowMillis = 5_000))

        assertNull(estimator.updateScan(scan(bytes = 1_000, finalCheck = true), 6_000))
        assertEquals(2_000L, estimator.updateScan(scan(bytes = 1_500, finalCheck = true), 8_000))
    }

    @Test fun zeroByteWorkUsesEntryCounts() {
        val estimator = SyncTimeEstimator()
        assertNull(estimator.updateScan(scan(completedEntries = 0, totalEntries = 4, bytes = 0, totalBytes = 0), 0))
        assertEquals(2_000L, estimator.updateScan(scan(completedEntries = 2, totalEntries = 4,
            bytes = 0, totalBytes = 0), 2_000))
    }

    @Test fun completingBytesThenSwitchingToEntriesStartsANewWarmup() {
        val estimator = SyncTimeEstimator()
        assertNull(estimator.updateScan(scan(completedEntries = 0, totalEntries = 2, bytes = 0, totalBytes = 10), 0))
        assertNull(estimator.updateScan(scan(completedEntries = 0, totalEntries = 2, bytes = 10, totalBytes = 10), 2_000))
        assertEquals(2_000L, estimator.updateScan(scan(completedEntries = 1, totalEntries = 2,
            bytes = 10, totalBytes = 10), 4_000))
    }

    @Test fun allUnitsBeforeFinishedRemainUnknownAndFinishedNeedsConsistentCounts() {
        val estimator = SyncTimeEstimator()
        val allChecked = scan(completedEntries = 2, totalEntries = 2, bytes = 100, totalBytes = 100)
        assertNull(estimator.updateScan(allChecked, 1_000))
        assertNull(estimator.updateScan(allChecked.copy(finished = true, completedEntries = 1), 2_000))
        assertEquals(0L, estimator.updateScan(allChecked.copy(finished = true), 3_000))
    }

    @Test fun completedTransferReturnsZeroAndUnknownTotalsReturnNull() {
        val estimator = SyncTimeEstimator()
        assertNull(estimator.updateTransfer(completed = 0, total = -1, bytes = 0, totalBytes = 100, nowMillis = 0))
        assertNull(estimator.updateTransfer(completed = 0, total = 1, bytes = 0, totalBytes = -1, nowMillis = 2_000))
        assertEquals(0L, estimator.updateTransfer(completed = 1, total = 1, bytes = 100,
            totalBytes = 100, nowMillis = 4_000))
    }

    @Test fun zeroTransferTotalsAreUnknownAndResetTheSampleWindow() {
        val estimator = SyncTimeEstimator()
        assertNull(estimator.updateTransfer(completed = 0, total = 1, bytes = 0, totalBytes = 100, nowMillis = 0))
        assertEquals(2_000L, estimator.updateTransfer(completed = 0, total = 1, bytes = 50,
            totalBytes = 100, nowMillis = 2_000))
        assertNull(estimator.updateTransfer(completed = 0, total = 0, bytes = 0, totalBytes = 0, nowMillis = 3_000))
        assertNull(estimator.updateTransfer(completed = 0, total = 1, bytes = 75,
            totalBytes = 100, nowMillis = 4_000))
        assertEquals(3_000L, estimator.updateTransfer(completed = 0, total = 1, bytes = 85,
            totalBytes = 100, nowMillis = 6_000))
    }

    @Test fun noProgressDoesNotInventRateAndAStallLowersTheEstimatedRate() {
        val estimator = SyncTimeEstimator()
        assertNull(estimator.updateTransfer(completed = 0, total = 10, bytes = 0, totalBytes = 10_000, nowMillis = 0))
        val fast = estimator.updateTransfer(completed = 0, total = 10, bytes = 1_000, totalBytes = 10_000, nowMillis = 2_000)
        assertEquals(18_000L, fast)
        val afterStall = estimator.updateTransfer(completed = 0, total = 10, bytes = 1_000, totalBytes = 10_000, nowMillis = 4_000)
        assertTrue(afterStall!! > fast!!)
        assertNull(estimator.updateTransfer(completed = 0, total = 10, bytes = 1_000, totalBytes = 10_000, nowMillis = 30_000))
    }

    @Test fun aLongStallIsIncludedInTheRateAfterProgressResumes() {
        val estimator = SyncTimeEstimator()
        assertNull(estimator.updateTransfer(completed = 0, total = 10, bytes = 0, totalBytes = 10_000, nowMillis = 0))
        assertEquals(18_000L, estimator.updateTransfer(completed = 0, total = 10, bytes = 1_000,
            totalBytes = 10_000, nowMillis = 2_000))
        val resumed = estimator.updateTransfer(completed = 0, total = 10, bytes = 1_100,
            totalBytes = 10_000, nowMillis = 30_000)
        assertTrue(resumed!! > 18_000L)
    }

    @Test fun metricSwitchAndBackwardClockBothRequireNewWarmup() {
        val estimator = SyncTimeEstimator()
        assertNull(estimator.updateTransfer(completed = 0, total = 3, bytes = 0, totalBytes = 100, nowMillis = 10_000))
        assertEquals(2_000L, estimator.updateTransfer(completed = 0, total = 3, bytes = 50,
            totalBytes = 100, nowMillis = 12_000))
        assertNull(estimator.updateTransfer(completed = 0, total = 3, bytes = 100, totalBytes = 100, nowMillis = 14_000))
        assertEquals(4_000L, estimator.updateTransfer(completed = 1, total = 3, bytes = 100,
            totalBytes = 100, nowMillis = 16_000))

        assertNull(estimator.updateTransfer(completed = 1, total = 3, bytes = 100, totalBytes = 100, nowMillis = 15_000))
        assertEquals(2_000L, estimator.updateTransfer(completed = 2, total = 3, bytes = 100,
            totalBytes = 100, nowMillis = 17_000))
    }

    @Test fun counterRegressionAndTotalsChangeResetSamples() {
        val estimator = SyncTimeEstimator()
        assertNull(estimator.updateTransfer(completed = 0, total = 4, bytes = 0, totalBytes = 100, nowMillis = 0))
        assertEquals(2_000L, estimator.updateTransfer(completed = 0, total = 4, bytes = 50,
            totalBytes = 100, nowMillis = 2_000))
        assertNull(estimator.updateTransfer(completed = 0, total = 4, bytes = 25, totalBytes = 100, nowMillis = 4_000))
        assertEquals(4_000L, estimator.updateTransfer(completed = 0, total = 4, bytes = 50,
            totalBytes = 100, nowMillis = 6_000))
        assertNull(estimator.updateTransfer(completed = 0, total = 4, bytes = 75, totalBytes = 200, nowMillis = 8_000))
    }

    @Test fun entryRegressionResetsByteBasedScanAndTransferRates() {
        val scanEstimator = SyncTimeEstimator()
        assertNull(scanEstimator.updateScan(scan(completedEntries = 2, totalEntries = 4,
            bytes = 100, totalBytes = 1_000), 0))
        assertNull(scanEstimator.updateScan(scan(completedEntries = 1, totalEntries = 4,
            bytes = 200, totalBytes = 1_000), 2_000))
        assertEquals(14_000L, scanEstimator.updateScan(scan(completedEntries = 1, totalEntries = 4,
            bytes = 300, totalBytes = 1_000), 4_000))

        val transferEstimator = SyncTimeEstimator()
        assertNull(transferEstimator.updateTransfer(completed = 2, total = 4, bytes = 100,
            totalBytes = 1_000, nowMillis = 0))
        assertNull(transferEstimator.updateTransfer(completed = 1, total = 4, bytes = 200,
            totalBytes = 1_000, nowMillis = 2_000))
        assertEquals(14_000L, transferEstimator.updateTransfer(completed = 1, total = 4, bytes = 300,
            totalBytes = 1_000, nowMillis = 4_000))
    }

    @Test fun sameTimestampReplacesTheLatestSampleWithoutDividingByZero() {
        val estimator = SyncTimeEstimator()
        assertNull(estimator.updateTransfer(completed = 0, total = 2, bytes = 0, totalBytes = 100, nowMillis = 1_000))
        assertNull(estimator.updateTransfer(completed = 0, total = 2, bytes = 10, totalBytes = 100, nowMillis = 1_000))
        assertEquals(16_000L, estimator.updateTransfer(completed = 0, total = 2, bytes = 20,
            totalBytes = 100, nowMillis = 3_000))
    }

    @Test fun longTotalsCannotOverflowEtaArithmetic() {
        val estimator = SyncTimeEstimator()
        assertNull(estimator.updateTransfer(completed = 0, total = 1, bytes = 0,
            totalBytes = Long.MAX_VALUE, nowMillis = 0))
        assertNull(estimator.updateTransfer(completed = 0, total = 1, bytes = 1,
            totalBytes = Long.MAX_VALUE, nowMillis = 2_000))

        estimator.reset()
        assertNull(estimator.updateTransfer(completed = 0, total = 1, bytes = Long.MAX_VALUE - 2,
            totalBytes = Long.MAX_VALUE, nowMillis = 0))
        assertEquals(2_000L, estimator.updateTransfer(completed = 0, total = 1, bytes = Long.MAX_VALUE - 1,
            totalBytes = Long.MAX_VALUE, nowMillis = 2_000))
    }

    @Test fun sampleWindowAdaptsAfterLongRunningProgress() {
        val estimator = SyncTimeEstimator()
        assertNull(estimator.updateTransfer(completed = 0, total = 1, bytes = 0, totalBytes = 100_000, nowMillis = 0))
        assertEquals(198_000L, estimator.updateTransfer(completed = 0, total = 1, bytes = 1_000,
            totalBytes = 100_000, nowMillis = 2_000))
        var estimate: Long? = null
        for (second in 3L..30L) {
            estimate = estimator.updateTransfer(completed = 0, total = 1, bytes = 1_000 + (second - 2) * 100,
                totalBytes = 100_000, nowMillis = second * 1_000)
        }
        assertTrue(estimate!! > 198_000L)
    }

    private fun scan(
        side: SyncSide? = SyncSide.LEFT,
        completedEntries: Int = 0,
        totalEntries: Int? = 1,
        bytes: Long = 0,
        totalBytes: Long? = 2_000,
        finalCheck: Boolean = false,
        finished: Boolean = false
    ) = SyncScanProgress(SyncScanStage.CHECKING, side, completedEntries, totalEntries, bytes, totalBytes,
        finalCheck, finished)
}
