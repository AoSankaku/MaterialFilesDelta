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

/** Started only by a visible user action; scheduled synchronization uses JobService. */
class SyncForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeWifiLock: WakeWifiLock? = null
    private var pending = 0
    private val taskIds = linkedSetOf<String>()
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
                showForeground(records.find { it.task.id in taskIds &&
                    it.status in setOf(SyncStatus.SCANNING, SyncStatus.SYNCING) })
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (unavailableAtStartup || !canRunSync()) {
            unavailableAtStartup = true
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val id = intent?.getStringExtra(EXTRA_ID)
        if (id == null) {
            if (pending == 0) stopSelf()
            return START_NOT_STICKY
        }
        val approval = intent.getStringExtra(EXTRA_APPROVAL)
        ++pending
        val started = SyncManager.runManual(id, approval) {
            taskIds -= id
            if (--pending == 0) stopSelf()
        }
        if (started) taskIds += id else if (--pending == 0) stopSelf()
        return START_NOT_STICKY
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
    }
}
