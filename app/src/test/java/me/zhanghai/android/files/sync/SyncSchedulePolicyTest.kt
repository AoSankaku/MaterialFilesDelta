package me.zhanghai.android.files.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncSchedulePolicyTest {
    @Test fun extendedIntervalsUseTheFullDurationWithoutOverflow() {
        for (minutes in listOf(4320, 10080, Int.MAX_VALUE)) {
            val task = record("custom", lastRun = 123, interval = minutes)
            val dueAt = 123L + minutes * 60_000L
            assertTrue(SyncSchedulePolicy.dueTasks(listOf(task), dueAt - 1).isEmpty())
            assertEquals(listOf("custom"), SyncSchedulePolicy.dueTasks(listOf(task), dueAt).map { it.task.id })
        }
    }
    @Test fun manualOnlyTasksAreNeverDueEvenWithExplicitBackgroundConsent() {
        val manual = listOf(SyncStatus.IDLE, SyncStatus.COMPLETE, SyncStatus.ERROR).flatMap { status ->
            listOf(0L, 100_000L).map { lastRun ->
                record("manual-$status-$lastRun", interval = 0, status = status, lastRun = lastRun)
                    .let { it.copy(task = it.task.copy(backgroundEnabledOverride = true)) }
            }
        }
        assertEquals(listOf("automatic"), SyncSchedulePolicy.dueTasks(
            manual + record("automatic"), Long.MAX_VALUE).map { it.task.id })
        assertTrue(SyncSchedulePolicy.dueTasks(manual, Long.MAX_VALUE, backgroundEnabled = false).isEmpty())
    }

    @Test fun interruptedExecutionWindowsDoNotStarveTasksThatNeverStarted() {
        val records = listOf(record("large", lastRun = 1_000), record("waiting"),
            record("oldest", lastRun = 100))
        assertEquals(listOf("waiting", "oldest", "large"),
            SyncSchedulePolicy.dueTasks(records, 1_000_000).map { it.task.id })
    }

    @Test fun individualIntervalsAndReviewStatesAreRespected() {
        val records = listOf(record("due", lastRun = 100_000),
            record("later", lastRun = 100_000, interval = 30),
            record("disabled", enabled = false),
            record("paused", status = SyncStatus.PAUSED),
            record("review", status = SyncStatus.DELETION_REVIEW),
            record("conflict", status = SyncStatus.CONFLICT),
            record("retry", status = SyncStatus.ERROR))
        assertEquals(listOf("retry", "due"),
            SyncSchedulePolicy.dueTasks(records, 1_000_000).map { it.task.id })
    }

    @Test fun backgroundOverridesResolveAgainstGlobalDefaultForDueTasks() {
        val records = listOf(
            record("inherit"),
            record("explicit_on").copy(task = record("explicit_on").task.copy(backgroundEnabledOverride = true)),
            record("explicit_off").copy(task = record("explicit_off").task.copy(backgroundEnabledOverride = false)),
            record("disabled", enabled = false).copy(
                task = record("disabled", enabled = false).task.copy(backgroundEnabledOverride = true)),
            record("paused", status = SyncStatus.PAUSED).copy(
                task = record("paused", status = SyncStatus.PAUSED).task.copy(backgroundEnabledOverride = true))
        )

        assertEquals(listOf("explicit_on"),
            SyncSchedulePolicy.dueTasks(records, 1_000_000, backgroundEnabled = false).map { it.task.id })
        assertEquals(listOf("inherit", "explicit_on"),
            SyncSchedulePolicy.dueTasks(records, 1_000_000, backgroundEnabled = true).map { it.task.id })
    }

    @Test fun scheduledCancellationUsesTheResolvedTaskSetting() {
        assertFalse(SyncSchedulePolicy.shouldCancelScheduledRun(
            SyncTask("on", "on", "left", "right", SyncMode.TWO_WAY, backgroundEnabledOverride = true), false))
        assertTrue(SyncSchedulePolicy.shouldCancelScheduledRun(
            SyncTask("off", "off", "left", "right", SyncMode.TWO_WAY, backgroundEnabledOverride = false), true))
        assertTrue(SyncSchedulePolicy.shouldCancelScheduledRun(
            SyncTask("inherit", "inherit", "left", "right", SyncMode.TWO_WAY), false))
    }

    private fun record(id: String, lastRun: Long = 0, interval: Int = 15,
        enabled: Boolean = true, status: SyncStatus = SyncStatus.IDLE) = SyncRecord(
        SyncTask(id, id, "left", "right", SyncMode.TWO_WAY,
            enabled = enabled, intervalMinutes = interval), status = status, lastRunMillis = lastRun)
}
