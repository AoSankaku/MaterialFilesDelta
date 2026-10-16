package me.zhanghai.android.files.sync

internal object SyncSchedulePolicy {
    const val MAX_ANCHOR_MILLIS = 253402300799999L

    fun isValidAnchor(value: Long?): Boolean = value == null || value in 0..MAX_ANCHOR_MILLIS

    fun dueTasks(
        records: List<SyncRecord>,
        nowMillis: Long,
        backgroundEnabled: Boolean = true,
        globalAnchorMillis: Long? = null
    ): List<SyncRecord> = records.filter {
        isDue(it, nowMillis, backgroundEnabled, globalAnchorMillis)
    }.sortedBy { it.lastRunMillis }

    fun isDue(
        record: SyncRecord,
        nowMillis: Long,
        backgroundEnabled: Boolean = true,
        globalAnchorMillis: Long? = null
    ): Boolean {
        val task = record.task
        if (!task.isSchedulingEnabled(backgroundEnabled) ||
            record.status !in setOf(SyncStatus.IDLE, SyncStatus.COMPLETE, SyncStatus.ERROR)) return false

        val periodMillis = task.intervalMinutes.toLong() * MILLIS_PER_MINUTE
        val anchorMillis = task.scheduleAnchor(globalAnchorMillis)
        if (!isValidAnchor(anchorMillis)) return false
        if (anchorMillis == null) {
            val lastRunMillis = record.lastRunMillis
            if (lastRunMillis == 0L) return true
            if (nowMillis < lastRunMillis || lastRunMillis > Long.MAX_VALUE - periodMillis) return false
            return nowMillis >= lastRunMillis + periodMillis
        }

        if (nowMillis < anchorMillis) return false
        if (record.lastRunMillis == 0L) return true
        // Since the anchor and now are nonnegative and now >= anchor, both subtraction steps are safe.
        val elapsedMillis = nowMillis - anchorMillis
        val latestSlotMillis = nowMillis - elapsedMillis % periodMillis
        return latestSlotMillis > record.lastRunMillis
    }

    fun shouldCancelScheduledRun(task: SyncTask, backgroundEnabled: Boolean): Boolean =
        !task.isBackgroundEnabled(backgroundEnabled)

    private const val MILLIS_PER_MINUTE = 60_000L
}
