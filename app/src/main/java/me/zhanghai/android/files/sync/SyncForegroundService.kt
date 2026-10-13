package me.zhanghai.android.files.sync

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.StartupRecovery
import me.zhanghai.android.files.util.WakeWifiLock

internal class SyncForegroundRequests {
    private data class Request(val taskId: String, val recoveryToken: String? = null)
    private val requestsByTicket = linkedMapOf<Long, Request>()
    private var nextTicket = 0L

    val isEmpty: Boolean get() = requestsByTicket.isEmpty()
    val size: Int get() = requestsByTicket.size

    fun add(taskId: String): Long {
        val ticket = ++nextTicket
        requestsByTicket[ticket] = Request(taskId)
        return ticket
    }

    fun addRecovery(token: String, taskId: String): Long {
        val ticket = ++nextTicket
        requestsByTicket[ticket] = Request(taskId, token)
        return ticket
    }

    fun remove(ticket: Long): Boolean = requestsByTicket.remove(ticket) != null

    fun taskIds(): Set<String> = requestsByTicket.values.filter { it.recoveryToken == null }
        .mapTo(linkedSetOf()) { it.taskId }
    fun recoveryTokens(): Set<String> = requestsByTicket.values.mapNotNullTo(linkedSetOf()) { it.recoveryToken }
    fun recoveryTaskIds(): Set<String> = requestsByTicket.values.filter { it.recoveryToken != null }
        .mapTo(linkedSetOf()) { it.taskId }
}

/** Started only by a visible user action; scheduled synchronization uses JobService. */
class SyncForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var wakeWifiLock: WakeWifiLock? = null
    private val requests = SyncForegroundRequests()
    private var unavailableAtStartup = false
    private var foregroundStarted = false
    private var setupFailure: Throwable? = null
    private var latestStartId = 0

    override fun onCreate() {
        super.onCreate()
        try {
            if (!canRunSync()) throw IllegalStateException(getString(R.string.sync_unavailable))
            SyncNotifications.createChannels(this)
            showForeground()
            foregroundStarted = true
            val lock = WakeWifiLock("FolderSync")
            wakeWifiLock = lock
            lock.isAcquired = true
            scope.launch {
                SyncManager.records.collect { records ->
                    refreshForeground(records)
                }
            }
        } catch (throwable: Throwable) {
            setupFailure = throwable
            unavailableAtStartup = !canRunSync()
            if (unavailableAtStartup) stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        if (intent?.action == ACTION_RECOVERY) {
            val token = intent.getStringExtra(EXTRA_RECOVERY_TOKEN)
            if (token == null) {
                stopIfEmpty(startId)
                return START_NOT_STICKY
            }
            val failure = setupFailure ?: if (unavailableAtStartup || !canRunSync()) {
                IllegalStateException(getString(R.string.sync_unavailable))
            } else if (!foregroundStarted || wakeWifiLock?.isAcquired != true) {
                IllegalStateException(getString(R.string.sync_recovery_service_unavailable))
            } else null
            if (failure != null) {
                SyncManager.failRecoveryRequest(token, failure)
                stopIfEmpty(startId)
                return START_NOT_STICKY
            }
            val taskId = SyncManager.recoveryRequestTaskId(token)
            if (taskId == null) {
                stopIfEmpty(startId)
                return START_NOT_STICKY
            }
            val ticket = requests.addRecovery(token, taskId)
            try {
                showRecoveryForeground(taskId)
                val accepted = SyncManager.acceptRecoveryRequest(token) {
                    mainHandler.post { finishRequest(ticket) }
                    Unit
                }
                if (!accepted) finishRequest(ticket)
            } catch (throwable: Throwable) {
                SyncManager.failRecoveryRequest(token, throwable)
                finishRequest(ticket)
            }
            return START_NOT_STICKY
        }
        if (setupFailure != null || unavailableAtStartup || !canRunSync()) {
            unavailableAtStartup = true
            stopIfEmpty(startId)
            return START_NOT_STICKY
        }
        if (intent?.action != null && intent.action != ACTION_RESUME) {
            stopIfEmpty(startId)
            return START_NOT_STICKY
        }
        val id = intent?.getStringExtra(EXTRA_ID)
        if (id == null) {
            stopIfEmpty(startId)
            return START_NOT_STICKY
        }
        val approval = intent.getStringExtra(EXTRA_APPROVAL)
        val ticket = requests.add(id)
        val onFinished = {
            mainHandler.post { finishRequest(ticket) }
            Unit
        }
        val started = if (intent?.action == ACTION_RESUME) SyncManager.resumeFromNotification(id, onFinished)
            else SyncManager.runManual(id, approval, onFinished)
        if (!started) finishRequest(ticket, startId)
        return START_NOT_STICKY
    }

    private fun finishRequest(ticket: Long, startId: Int? = null) {
        val removed = requests.remove(ticket)
        if (requests.isEmpty) {
            stopIfEmpty(startId ?: latestStartId)
        } else if (removed) {
            refreshForeground()
        }
    }

    private fun refreshForeground(records: List<SyncRecord> = SyncManager.records.value) {
        val recoveryId = requests.recoveryTaskIds().firstOrNull()
        if (recoveryId != null) {
            showRecoveryForeground(recoveryId)
        } else {
            val requestedIds = requests.taskIds()
            val requested = records.filter { it.task.id in requestedIds }
            showForeground(requested.firstOrNull {
                it.status in setOf(SyncStatus.SCANNING, SyncStatus.SYNCING)
            } ?: requested.firstOrNull { it.status == SyncStatus.PAUSED && it.detail == "pausing" })
        }
    }

    private fun stopIfEmpty(startId: Int) {
        if (requests.isEmpty) stopSelfResult(startId)
    }

    private fun showForeground(record: SyncRecord? = null) {
        val notification = SyncNotifications.progress(this, record)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(SyncNotifications.FOREGROUND_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else startForeground(SyncNotifications.FOREGROUND_ID, notification)
    }

    private fun showRecoveryForeground(taskId: String) {
        val notification = SyncNotifications.recoveryProgress(this, taskId)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(SyncNotifications.FOREGROUND_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else startForeground(SyncNotifications.FOREGROUND_ID, notification)
        foregroundStarted = true
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        if (canRunSync()) SyncManager.cancelManual()
        requests.recoveryTokens().forEach(SyncManager::stopRecoveryRequest)
        stopSelfResult(startId)
    }

    override fun onDestroy() {
        if (canRunSync()) SyncManager.cancelManual()
        requests.recoveryTokens().forEach(SyncManager::stopRecoveryRequest)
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
        const val EXTRA_RECOVERY_TOKEN = "sync_recovery_request_token"
        const val ACTION_RESUME = "me.zhanghai.android.files.sync.action.RESUME_FROM_NOTIFICATION"
        const val ACTION_RECOVERY = "me.zhanghai.android.files.sync.action.RECOVERY"
    }
}
