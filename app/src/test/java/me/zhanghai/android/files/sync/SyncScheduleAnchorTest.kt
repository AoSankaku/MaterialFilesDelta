/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class SyncScheduleAnchorTest {
    private val anchor = Instant.parse("2026-10-16T03:00:00Z").toEpochMilli()
    private val hour = 60 * 60_000L

    @Test fun storedAnchorsAcceptOnlySupportedEpochDatesOrRelativeMode() {
        assertTrue(SyncSchedulePolicy.isValidAnchor(null))
        assertTrue(SyncSchedulePolicy.isValidAnchor(0))
        assertTrue(SyncSchedulePolicy.isValidAnchor(SyncSchedulePolicy.MAX_ANCHOR_MILLIS))
        assertFalse(SyncSchedulePolicy.isValidAnchor(-1))
        assertFalse(SyncSchedulePolicy.isValidAnchor(SyncSchedulePolicy.MAX_ANCHOR_MILLIS + 1))
        assertFalse(SyncSchedulePolicy.isValidAnchor(Long.MAX_VALUE))
    }

    @Test fun globalAnchorWaitsUntilTheFirstScheduledDateAndTime() {
        val task = record()
        assertFalse(due(task, anchor - 1, anchor))
        assertTrue(due(task, anchor, anchor))
        assertTrue(due(task, anchor + hour, anchor))
    }

    @Test fun manualSyncDoesNotMoveThe72HourGrid() {
        val task = record(lastRun = anchor + 10 * hour)
        assertFalse(due(task, anchor + 72 * hour - 1, anchor))
        assertTrue(due(task, anchor + 72 * hour, anchor))
        val started = task.copy(lastRunMillis = anchor + 72 * hour + 5 * 60_000)
        assertFalse(due(started, anchor + 144 * hour - 1, anchor))
        assertTrue(due(started, anchor + 144 * hour, anchor))
    }

    @Test fun overdueSchedulesCoalesceAndDoNotRepeatTheSameSlot() {
        val task = record(lastRun = anchor)
        val now = anchor + 10 * 72 * hour + 10 * 60_000
        assertTrue(due(task, now, anchor))
        assertFalse(due(task.copy(lastRunMillis = now), now + 60_000, anchor))
    }

    @Test fun taskOverrideCanUseItsOwnAnchorOrThePreviousRun() {
        val futureGlobal = anchor + 24 * hour
        val inherited = record()
        val ownAnchor = inherited.copy(task = inherited.task.copy(
            scheduleAnchorOverride = true, scheduleAnchorMillis = anchor))
        val relative = inherited.copy(task = inherited.task.copy(
            scheduleAnchorOverride = true, scheduleAnchorMillis = null))
        assertFalse(due(inherited, anchor, futureGlobal))
        assertTrue(due(ownAnchor, anchor, futureGlobal))
        assertTrue(due(relative, anchor, futureGlobal))
        assertEquals(anchor, ownAnchor.task.scheduleAnchor(futureGlobal))
        assertNull(relative.task.scheduleAnchor(futureGlobal))
        assertEquals(futureGlobal, inherited.task.scheduleAnchor(futureGlobal))
    }

    @Test fun relativeSchedulingAndManualOnlyAndReviewGuardsStayIntact() {
        val task = record(lastRun = anchor)
        assertFalse(due(task, anchor + 72 * hour - 1, null))
        assertTrue(due(task, anchor + 72 * hour, null))
        assertFalse(due(task.copy(task = task.task.copy(intervalMinutes = 0)), Long.MAX_VALUE, anchor))
        for (status in listOf(SyncStatus.SCANNING, SyncStatus.SYNCING, SyncStatus.PAUSED,
                SyncStatus.CONFLICT, SyncStatus.DELETION_REVIEW)) {
            assertFalse(due(task.copy(status = status), anchor + 100 * hour, anchor))
        }
        assertFalse(SyncSchedulePolicy.isDue(task, anchor + 100 * hour, false, anchor))
    }

    @Test fun anchoredChecksHandleClockRollbackAndLargeDurationsWithoutOverflow() {
        assertFalse(due(record(lastRun = anchor + 100 * hour), anchor + 72 * hour, anchor))
        val task = record(lastRun = anchor).let {
            it.copy(task = it.task.copy(intervalMinutes = Int.MAX_VALUE))
        }
        val next = anchor + Int.MAX_VALUE * 60_000L
        assertFalse(due(task, next - 1, anchor))
        assertTrue(due(task, next, anchor))
        assertTrue(due(task, Long.MAX_VALUE, anchor))
        assertFalse(due(task.copy(lastRunMillis = Long.MAX_VALUE), Long.MAX_VALUE, anchor))
    }

    private fun record(lastRun: Long = 0) = SyncRecord(
        SyncTask("anchored", "Anchored", "left", "right", SyncMode.TWO_WAY,
            intervalMinutes = 4320), lastRunMillis = lastRun)

    private fun due(record: SyncRecord, now: Long, global: Long?): Boolean {
        val expected = SyncSchedulePolicy.isDue(record, now, true, global)
        assertEquals(expected, SyncSchedulePolicy.dueTasks(listOf(record), now, true, global).isNotEmpty())
        return expected
    }
}
