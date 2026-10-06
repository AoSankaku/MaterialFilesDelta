package me.zhanghai.android.files.sync

import android.app.job.JobParameters
import android.app.job.JobService
import me.zhanghai.android.files.app.StartupRecovery

/** Platform scheduled work survives UI closure and reboot without a permanent service. */
class SyncJobService : JobService() {
    private var active: JobParameters? = null
    private var taskIds = emptyList<String>()
    private var remaining = 0
    private var generation = 0L

    override fun onStartJob(params: JobParameters): Boolean {
        if (StartupRecovery.shouldRecover || !SyncManager.isInitialized) return false
        active = params
        val invocation = ++generation
        taskIds = SyncManager.runScheduled {
            if (generation == invocation && active != null && --remaining == 0) {
                active = null
                jobFinished(params, false)
            }
        }
        remaining = taskIds.size
        if (remaining == 0) {
            active = null
            return false
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        if (active?.jobId == params.jobId) {
            ++generation
            active = null
            SyncManager.cancelScheduled(taskIds)
            taskIds = emptyList()
        }
        return true
    }

    override fun onDestroy() {
        ++generation
        if (active != null) SyncManager.cancelScheduled(taskIds)
        active = null
        super.onDestroy()
    }
}
