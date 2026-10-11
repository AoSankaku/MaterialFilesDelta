package me.zhanghai.android.files.sync

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import me.zhanghai.android.files.app.StartupRecovery
import me.zhanghai.android.files.util.WakeWifiLock

internal class SyncForegroundRequests {
    private val taskIdsByTicket = linkedMapOf<Long, String>()
    private var nextTicket = 0L

    val isEmpty: Boolean get() = taskIdsByTicket.isEmpty()
    val size: Int get() = taskIdsByTicket.size

    fun add(taskId: String): Long {
        val ticket = ++nextTicket
        taskIdsByTicket[ticket] = taskId
        return ticket
    }

    fun remove(ticket: Long): Boolean = taskIdsByTicket.remove(ticket) != null

    fun taskIds(): Set<String> = taskIdsByTicket.values.toSet()
}

/** Started only by a visible user action; scheduled synchronization uses JobService. */
class SyncForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeWifiLock: WakeWifiLock? = null
    private val requests = SyncForegroundRequests()
    private var unavailableAtStartup = false
    private var foregroundStarted = false

    override fun onCreate() {
        super.onCreate()
        if (!canRunSync()) {
            unavailableAtStartup = true
            stopSelf()
            return
        }
        SyncNotifications.createChannels(this)
        showForeground()
        foregroundStarted = true
        wakeWifiLock = WakeWifiLock("FolderSync").apply { isAcquired = true }
        scope.launch {
            SyncManager.records.collect { records ->
                val requestedIds = requests.taskIds()
                val requested = records.filter { it.task.id in requestedIds }
                showForeground(requested.firstOrNull {
                    it.status in setOf(SyncStatus.SCANNING, SyncStatus.SYNCING)
                } ?: requested.firstOrNull { it.status == SyncStatus.PAUSED && it.detail == "pausing" })
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (unavailableAtStartup || !canRunSync()) {
            unavailableAtStartup = true
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action != null && intent.action != ACTION_RESUME) {
            if (requests.isEmpty) stopSelf(startId)
            return START_NOT_STICKY
        }
        val id = intent?.getStringExtra(EXTRA_ID)
        if (id == null) {
            if (requests.isEmpty) stopSelf(startId)
            return START_NOT_STICKY
        }
        val approval = intent.getStringExtra(EXTRA_APPROVAL)
        val ticket = requests.add(id)
        val onFinished = { finishRequest(ticket) }
        val started = if (intent?.action == ACTION_RESUME) SyncManager.resumeFromNotification(id, onFinished)
            else SyncManager.runManual(id, approval, onFinished)
        if (!started) finishRequest(ticket, startId)
        return START_NOT_STICKY
    }

    private fun finishRequest(ticket: Long, startId: Int? = null) {
        if (requests.remove(ticket) && requests.isEmpty) {
            if (startId == null) stopSelf() else stopSelf(startId)
        }
    }

    private fun showForeground(record: SyncRecord? = null) {
        val notification = SyncNotifications.progress(this, record)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(SyncNotifications.FOREGROUND_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else startForeground(SyncNotifications.FOREGROUND_ID, notification)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        if (canRunSync()) SyncManager.cancelManual()
        stopSelf()
    }

    override fun onDestroy() {
        if (canRunSync()) SyncManager.cancelManual()
        scope.cancel()
        wakeWifiLock?.let { if (it.isAcquired) it.isAcquired = false }
        if (foregroundStarted) {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        super.onDestroy()
    }

    private fun canRunSync(): Boolean = !StartupRecovery.shouldRecover && SyncManager.isInitialized

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val EXTRA_ID = "sync_task_id"
        const val EXTRA_APPROVAL = "sync_approved_plan"
        const val ACTION_RESUME = "me.zhanghai.android.files.sync.action.RESUME_FROM_NOTIFICATION"
    }
}
