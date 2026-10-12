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
        assertEquals(scan.text, display.text)
        assertEquals(scan.progress, display.progress)
    }

    @Test fun unknownTotalsShowTheCheckedCapacityWithoutAnInventedPercentage() {
        val record = SyncRecord(task, status = SyncStatus.SCANNING, bytes = 512L * 1024 * 1024)
        val display = SyncProgressPresentation.from(context, record)
        assertNull(display.progress)
        assertTrue(display.text.contains(Formatter.formatFileSize(context, record.bytes)))
        assertFalse(display.text.contains("%"))
    }
}
