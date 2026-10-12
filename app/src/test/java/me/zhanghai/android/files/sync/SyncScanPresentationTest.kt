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
class SyncScanPresentationTest {
    private val task = SyncTask("scan", "Photos", "file:///left", "file:///right", SyncMode.TWO_WAY)
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun discoveryShowsTheActiveFolderAndFoundCountWithoutAPercentage() {
        val display = present(SyncScanProgress(SyncScanStage.DISCOVERING, SyncSide.RIGHT, 123))
        assertNull(display.progress)
        assertTrue(display.summary.contains("Right folder"))
        assertTrue(display.details!!.contains("123"))
        assertFalse(display.text.contains("%"))
    }

    @Test fun checkingALargeFileUsesBytesBeforeAnyEntryCompletes() {
        val scan = SyncScanProgress(SyncScanStage.CHECKING, SyncSide.LEFT, 0, 1, 512, 1024)
        val display = present(scan)
        assertEquals(500, display.progress)
        assertTrue(display.summary.contains("both folders 50%"))
        assertEquals("Checked ${Formatter.formatFileSize(context, 512)} of ${Formatter.formatFileSize(context, 1024)} · 0 of 1 items", display.details)
    }

    @Test fun zeroByteFilesAndFoldersUseItemCounts() {
        assertEquals(500, present(SyncScanProgress(SyncScanStage.CHECKING, SyncSide.RIGHT, 2, 4, 0, 0)).progress)
        assertEquals(1000, present(SyncScanProgress(SyncScanStage.CHECKING, SyncSide.RIGHT, 4, 4, 0, 0, finished = true)).progress)
        assertEquals(0, present(SyncScanProgress(SyncScanStage.CHECKING, SyncSide.RIGHT, 0, 0, 0, 0)).progress)
        assertEquals(1000, present(SyncScanProgress(SyncScanStage.CHECKING, SyncSide.RIGHT, 0, 0, 0, 0, finished = true)).progress)
    }

    @Test fun allBytesDoNotClaimCompletionWhileEmptyEntriesRemain() {
        val scan = SyncScanProgress(SyncScanStage.CHECKING, SyncSide.RIGHT, 1, 2, 1024, 1024)
        assertEquals(999, present(scan).progress)
        assertTrue(present(scan).summary.contains("99%"))
        assertEquals(999, present(scan.copy(completedEntries = 2)).progress)
        assertEquals(1000, present(scan.copy(completedEntries = 2, finished = true)).progress)
    }

    @Test fun longByteTotalsDoNotOverflowOrRoundUpBeforeCompletion() {
        val scan = SyncScanProgress(SyncScanStage.CHECKING, SyncSide.RIGHT, 1, 2, Long.MAX_VALUE / 2, Long.MAX_VALUE)
        assertEquals(500, present(scan).progress)
        assertEquals(999, present(scan.copy(checkedBytes = Long.MAX_VALUE - 1, completedEntries = 2)).progress)
        assertEquals(1000, present(scan.copy(checkedBytes = Long.MAX_VALUE, completedEntries = 2, finished = true)).progress)
    }

    @Test @Config(qualifiers = "ja") fun finalVerificationIsClearlyLabeledInJapanese() {
        val display = present(SyncScanProgress(SyncScanStage.CHECKING, SyncSide.RIGHT, 1, 2, 512, 1024, true))
        assertEquals("最終確認：両フォルダー全体 50%・右側を確認中", display.summary)
        assertTrue(display.details!!.startsWith("確認済み"))
    }

    private fun present(progress: SyncScanProgress) = SyncScanPresentation.from(context,
        SyncRecord(task, status = SyncStatus.SCANNING, scanProgress = progress))
}
