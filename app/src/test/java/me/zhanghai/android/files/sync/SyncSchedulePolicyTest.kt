package me.zhanghai.android.files.sync

import org.junit.Assert.assertEquals
import org.junit.Test

class SyncSchedulePolicyTest {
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

    private fun record(id: String, lastRun: Long = 0, interval: Int = 15,
        enabled: Boolean = true, status: SyncStatus = SyncStatus.IDLE) = SyncRecord(
        SyncTask(id, id, "left", "right", SyncMode.TWO_WAY,
            enabled = enabled, intervalMinutes = interval), status = status, lastRunMillis = lastRun)
}
