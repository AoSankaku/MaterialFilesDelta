package me.zhanghai.android.files.sync

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.Build

internal object SyncScheduler {
    private const val JOB_ID = 0x73790004
    private const val PERIOD = 15 * 60_000L

    fun reschedule(context: Context, enabled: Boolean): Boolean {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        if (!enabled) {
            scheduler.cancel(JOB_ID)
            return true
        }
        // Don't reset the periodic clock whenever the app/screen opens.
        if (scheduler.allPendingJobs.any { it.id == JOB_ID }) return true
        val builder = JobInfo.Builder(JOB_ID, ComponentName(context, SyncJobService::class.java))
            .setPeriodic(PERIOD).setPersisted(true)
        if (Build.VERSION.SDK_INT >= 26) builder.setRequiresBatteryNotLow(true)
        return scheduler.schedule(builder.build()) == JobScheduler.RESULT_SUCCESS
    }
}
