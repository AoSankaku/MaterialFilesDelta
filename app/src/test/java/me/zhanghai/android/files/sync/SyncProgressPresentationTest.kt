/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import android.text.format.Formatter
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class SyncProgressPresentationTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val task = SyncTask("progress", "Photos", "file:///left", "file:///right", SyncMode.TWO_WAY)

    @Test fun transferProgressUsesCapacityBeforeTheFirstOperationCompletes() {
        val bytes = 512L * 1024 * 1024
        val record = SyncRecord(task, status = SyncStatus.SYNCING, total = 4, bytes = bytes, totalBytes = bytes * 2)
        val display = SyncProgressPresentation.from(context, record)
        assertEquals(500, display.progress)
        assertTrue(display.summary.contains("50%"))
        assertTrue(display.summary.contains(Formatter.formatFileSize(context, bytes)))
        assertTrue(display.summary.contains(Formatter.formatFileSize(context, bytes * 2)))
        assertTrue(display.details!!.contains("0 of 4"))
    }

    @Test fun emptyFileAndDirectoryOperationsUseTheirCompletionPercentage() {
        val record = SyncRecord(task, status = SyncStatus.SYNCING, completed = 3, total = 7)
        val display = SyncProgressPresentation.from(context, record)
        assertEquals(428, display.progress)
        assertTrue(display.summary.contains("42%"))
        assertTrue(display.summary.contains("3 of 7"))
    }

    @Test fun scanFiguresRemainIdenticalToTheScanCalculation() {
        val record = SyncRecord(task, status = SyncStatus.SCANNING, scanProgress =
            SyncScanProgress(SyncScanStage.CHECKING, SyncSide.RIGHT, 1, 2, 512, 1024))
        val scan = SyncScanPresentation.from(context, record)
        val display = SyncProgressPresentation.from(context, record)
        assertEquals(scan.summary, display.summary)
        assertEquals(scan.details, display.details)
        assertEquals(scan.progress, display.progress)
        assertTrue(display.remainingText!!.contains("estimating"))
    }

    @Test fun unknownTotalsShowTheCheckedCapacityWithoutAnInventedPercentage() {
        val record = SyncRecord(task, status = SyncStatus.SCANNING, bytes = 512L * 1024 * 1024)
        val display = SyncProgressPresentation.from(context, record)
        assertNull(display.progress)
        assertTrue(display.text.contains(Formatter.formatFileSize(context, record.bytes)))
        assertFalse(display.text.contains("%"))
    }

    @Test @Config(qualifiers = "ja") fun scanAndFinalVerificationEstimatesHaveJapanesePhaseLabels() {
        val record = SyncRecord(task, status = SyncStatus.SCANNING, estimatedRemainingMillis = 90_000,
            scanProgress = SyncScanProgress(SyncScanStage.CHECKING, SyncSide.RIGHT, 1, 2, 512, 1024))
        assertEquals("スキャンの残り：約2分", SyncProgressPresentation.from(context, record).remainingText)
        val final = record.copy(estimatedRemainingMillis = 65L * 60_000,
            scanProgress = record.scanProgress!!.copy(finalCheck = true))
        assertEquals("最終確認の残り：約1時間5分", SyncProgressPresentation.from(context, final).remainingText)
    }

    @Test fun transferEstimateExplainsThatFinalVerificationFollows() {
        val record = SyncRecord(task, status = SyncStatus.SYNCING, total = 4,
            bytes = 512, totalBytes = 1024, estimatedRemainingMillis = 300_000)
        val display = SyncProgressPresentation.from(context, record)
        assertEquals("Transfer time left: about 5 minutes", display.remainingText)
        assertTrue(display.text.contains("A final folder check follows"))
    }

    @Test fun discoveryDoesNotReuseAnEstimateFromThePreviousPhase() {
        val record = SyncRecord(task, status = SyncStatus.SCANNING, estimatedRemainingMillis = 300_000,
            scanProgress = SyncScanProgress(SyncScanStage.DISCOVERING, SyncSide.LEFT, 123))
        val display = SyncProgressPresentation.from(context, record)
        assertEquals("Scan time left: calculating total work…", display.remainingText)
        assertNull(display.progress)
    }

    @Test fun formattingHandlesShortAndVeryLargeDurationsWithoutOverflow() {
        assertEquals("finishing shortly", SyncProgressPresentation.formatRemaining(context, 0))
        assertEquals("about a minute or less", SyncProgressPresentation.formatRemaining(context, 59_000))
        assertEquals("about 1 minute", SyncProgressPresentation.formatRemaining(context, 60_000))
        assertEquals("about 1 d 1 h", SyncProgressPresentation.formatRemaining(context, 25L * 60 * 60_000))
        assertTrue(SyncProgressPresentation.formatRemaining(context, Long.MAX_VALUE).isNotEmpty())
    }
}
