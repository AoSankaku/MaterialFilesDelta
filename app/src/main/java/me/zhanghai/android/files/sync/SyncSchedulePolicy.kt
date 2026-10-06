package me.zhanghai.android.files.sync

internal object SyncSchedulePolicy {
    fun dueTasks(records: List<SyncRecord>, nowMillis: Long): List<SyncRecord> = records.filter {
        it.task.enabled && it.status in setOf(SyncStatus.IDLE, SyncStatus.COMPLETE, SyncStatus.ERROR) &&
            (it.lastRunMillis == 0L || nowMillis - it.lastRunMillis >= it.task.intervalMinutes * 60_000L)
    }.sortedBy { it.lastRunMillis }
}
