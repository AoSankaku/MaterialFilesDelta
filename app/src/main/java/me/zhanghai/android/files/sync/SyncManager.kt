package me.zhanghai.android.files.sync

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java8.nio.file.Path
import java8.nio.file.Paths
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.app.StartupRecovery
import me.zhanghai.android.files.provider.common.NetworkTransferContext
import java.io.InterruptedIOException
import java.io.File
import java.net.URI
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/** Serializes all sync tasks, including manual and scheduled runs. */
object SyncManager {
    private val lock = Any()
    private val repository by lazy { SyncRepository(application) }
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "FolderSync").apply { isDaemon = true }
    }
    private val handler = Handler(Looper.getMainLooper())
    private val runs = mutableMapOf<String, Run>()
    private val mutableRecords = MutableStateFlow<List<SyncRecord>>(emptyList())
    val records: StateFlow<List<SyncRecord>> = mutableRecords
    private val mutableSettings = MutableStateFlow(SyncSettings())
    val settings: StateFlow<SyncSettings> = mutableSettings
    private var initialized = false
    internal val isInitialized: Boolean get() = synchronized(lock) { initialized }

    val backgroundEnabled: Boolean get() = synchronized(lock) { repository.backgroundEnabled }
    val blockMobileTwoWay: Boolean get() = synchronized(lock) { repository.blockMobileTwoWay }
    val bandwidthLimitMbps: Int get() = synchronized(lock) { repository.bandwidthLimitMbps }

    fun setBlockMobileTwoWay(enabled: Boolean) {
        synchronized(lock) {
            repository.blockMobileTwoWay = enabled
            publishSettingsLocked()
            runs.values.forEach { run ->
                currentTaskLocked(run.id)?.let { task ->
                    if (SyncNetworkPolicy.blocked(application, task, repository.blockMobileTwoWay)) run.blockMobileData()
                }
            }
        }
    }

    fun setTaskBlockMobileTwoWayOverride(id: String, value: Boolean?): Boolean = synchronized(lock) {
        val record = currentRecordLocked(id) ?: return@synchronized false
        mutateLocked(id) { it.copy(task = it.task.copy(blockMobileTwoWayOverride = value)) }
        val task = currentTaskLocked(id) ?: return@synchronized false
        if (SyncNetworkPolicy.blocked(application, task, repository.blockMobileTwoWay)) {
            runs[id]?.blockMobileData()
        }
        true
    }

    fun setBandwidthLimitMbps(limit: Int) {
        require(limit in 0..10000)
        synchronized(lock) { repository.bandwidthLimitMbps = limit }
    }

    internal fun initialize() {
        synchronized(lock) {
            if (initialized) return
            val hasConfiguration = File(application.noBackupFilesDir, "folder-sync.db").isFile
            if (hasConfiguration) {
                publishSettingsLocked()
                repository.recoverInterrupted()
                publishLocked()
            } else {
                mutableSettings.value = SyncSettings()
            }
            SyncNotifications.createChannels(application)
            if (hasConfiguration) {
                reschedule(application)
            }
            initialized = true
        }
    }

    fun refresh() {
        synchronized(lock) {
            publishLocked()
            publishSettingsLocked()
        }
    }

    fun addTask(
        name: String, left: Path, right: Path, mode: SyncMode,
        intervalMinutes: Int = 15, logEnabled: Boolean = true
    ) {
        require(intervalMinutes in 15..1440)
        SyncRunner.validateRoots(left, right)
        synchronized(lock) {
            val leftUri = left.toAbsolutePath().normalize().toUri().toString()
            val rightUri = right.toAbsolutePath().normalize().toUri().toString()
            require(repository.list().none { it.task.leftUri == leftUri && it.task.rightUri == rightUri })
            repository.insert(SyncRecord(SyncTask(UUID.randomUUID().toString(),
                name.ifBlank { "Sync" }, leftUri, rightUri, mode,
                intervalMinutes = intervalMinutes, logEnabled = logEnabled)))
            publishLocked()
        }
        reschedule(application)
    }

    fun setTaskEnabled(id: String, enabled: Boolean) {
        synchronized(lock) {
            if (!enabled) cancelLocked(id)
            mutateLocked(id) {
                // Enabling a task must not silently grant a deletion approval or resolve a conflict.
                val status = if (!enabled) SyncStatus.PAUSED
                    else if (it.status == SyncStatus.PAUSED) SyncStatus.IDLE else it.status
                it.copy(task = it.task.copy(enabled = enabled), status = status)
            }
        }
        if (!enabled) SyncNotifications.clearPaused(application, id)
        reschedule(application)
    }

    fun setTaskBackgroundOverride(context: Context, id: String, value: Boolean?): Boolean {
        val oldOverride: Boolean?
        val effectiveBackground: Boolean
        synchronized(lock) {
            val record = currentRecordLocked(id) ?: return false
            val task = record.task.copy(backgroundEnabledOverride = value)
            effectiveBackground = task.isBackgroundEnabled(repository.backgroundEnabled)
            if (effectiveBackground && !notificationsAllowed(context)) return false
            oldOverride = record.task.backgroundEnabledOverride
            mutateLocked(id) { it.copy(task = task) }
            if (!effectiveBackground) runs[id]?.takeIf { !it.manual }?.cancel(retryAllowed = true)
        }
        if (!reschedule(context) && effectiveBackground) {
            synchronized(lock) {
                mutateLocked(id) { it.copy(task = it.task.copy(backgroundEnabledOverride = oldOverride)) }
            }
            return false
        }
        return true
    }

    fun setLogging(id: String, enabled: Boolean) {
        synchronized(lock) { mutateLocked(id) { it.copy(task = it.task.copy(logEnabled = enabled)) } }
    }

    fun deleteTask(id: String) {
        synchronized(lock) {
            cancelLocked(id)
            repository.remove(id)
            publishLocked()
        }
        SyncNotifications.clearAttention(application, id)
        SyncNotifications.clearPaused(application, id)
        reschedule(application)
    }

    fun pause(id: String) {
        synchronized(lock) {
            cancelLocked(id)
            mutateLocked(id) { it.copy(status = SyncStatus.PAUSED) }
            logLocked(id, "PAUSED")
        }
    }

    /** A notification Pause can only cancel the still-active scan/transfer it was created for. */
    internal fun pauseFromNotification(id: String): Boolean = synchronized(lock) {
        if (!initialized || StartupRecovery.shouldRecover) return@synchronized false
        val run = runs[id] ?: return@synchronized false
        val record = currentRecordLocked(id) ?: return@synchronized false
        if (record.status !in setOf(SyncStatus.SCANNING, SyncStatus.SYNCING)) return@synchronized false
        run.cancel()
        mutateLocked(id) { it.copy(status = SyncStatus.PAUSED, detail = "pausing") }
        logLocked(id, "PAUSED")
        true
    }

    fun logs(id: String): List<SyncLog> = synchronized(lock) { repository.logs(id) }
    fun clearLogs(id: String) = synchronized(lock) { repository.clearLogs(id) }

    fun notificationsAllowed(context: Context): Boolean =
        NotificationManagerCompat.from(context).areNotificationsEnabled() && SyncNotifications.channelsAllowed(context) &&
            (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context,
                Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    fun setBackgroundEnabled(context: Context, enabled: Boolean): Boolean {
        if (enabled && !notificationsAllowed(context)) return false
        synchronized(lock) {
            repository.backgroundEnabled = enabled
            publishSettingsLocked()
            if (!enabled) runs.values.filter { !it.manual }.forEach { run ->
                currentTaskLocked(run.id)?.let { task ->
                    if (SyncSchedulePolicy.shouldCancelScheduledRun(task, enabled)) run.cancel(retryAllowed = true)
                }
            }
        }
        if (!reschedule(context) && enabled) {
            synchronized(lock) {
                repository.backgroundEnabled = false
                publishSettingsLocked()
            }
            return false
        }
        return true
    }

    fun reschedule(context: Context): Boolean = synchronized(lock) {
        val shouldSchedule = notificationsAllowed(context) && repository.list().any {
            it.task.enabled && it.task.isBackgroundEnabled(repository.backgroundEnabled)
        }
        SyncScheduler.reschedule(context, shouldSchedule)
    }

    fun startNow(context: Context, id: String, approvedFingerprint: String? = null) {
        require(notificationsAllowed(context)) { "Notifications are required for synchronization" }
        val record = synchronized(lock) { repository.list().find { it.task.id == id } } ?: return
        if (record.status == SyncStatus.DELETION_REVIEW && approvedFingerprint == null) return
        if (approvedFingerprint != null && approvedFingerprint != record.pendingPlanFingerprint) return
        val intent = Intent(context, SyncForegroundService::class.java)
            .putExtra(SyncForegroundService.EXTRA_ID, id)
            .putExtra(SyncForegroundService.EXTRA_APPROVAL, approvedFingerprint)
        ContextCompat.startForegroundService(context, intent)
    }

    internal fun runManual(id: String, approval: String?, onFinished: () -> Unit): Boolean =
        enqueue(id, true, approval, onFinished)

    internal fun resumeFromNotification(id: String, onFinished: () -> Unit): Boolean =
        enqueue(id, true, null, onFinished, requireNotificationResume = true)

    internal fun runScheduled(onFinished: () -> Unit): List<String> {
        if (!notificationsAllowed(application)) return emptyList()
        val due = synchronized(lock) {
            SyncSchedulePolicy.dueTasks(repository.list(), System.currentTimeMillis(), repository.backgroundEnabled)
        }
        return due.mapNotNull { if (enqueue(it.task.id, false, null, onFinished)) it.task.id else null }
    }

    internal fun cancelScheduled(ids: List<String>) {
        synchronized(lock) { ids.forEach { id -> runs[id]?.takeIf { !it.manual }?.cancel(retryAllowed = true) } }
    }

    internal fun cancelManual() {
        synchronized(lock) { runs.values.filter { it.manual }.forEach { it.cancel() } }
    }

    private fun enqueue(id: String, manual: Boolean, approval: String?, onFinished: () -> Unit,
        requireNotificationResume: Boolean = false): Boolean {
        synchronized(lock) {
            if (requireNotificationResume && (!initialized || StartupRecovery.shouldRecover ||
                    !notificationsAllowed(application))) return false
            if (id in runs) return false
            val record = repository.get(id) ?: return false
            if (requireNotificationResume && !SyncNotifications.isNotificationResumable(record)) return false
            if (!manual && (!record.task.isBackgroundEnabled(repository.backgroundEnabled) || !record.task.enabled ||
                    record.status !in setOf(SyncStatus.IDLE, SyncStatus.COMPLETE, SyncStatus.ERROR))) return false
            if (record.status == SyncStatus.DELETION_REVIEW && approval == null) return false
            if (approval != null && approval != record.pendingPlanFingerprint) return false
            if (SyncNetworkPolicy.blocked(application, record.task, repository.blockMobileTwoWay)) {
                // Keep deletion/conflict review intact when no execution has taken place.
                mutateLocked(id, SyncNetworkPolicy::deferredBeforeStart)
                if (record.detail != "mobile_data") logLocked(id, "MOBILE_DATA_BLOCKED")
                return false
            }
            val run = Run(id, manual)
            runs[id] = run
            SyncNotifications.clearPaused(application, id)
            mutateLocked(id) { it.copy(status = SyncStatus.SCANNING, completed = 0, total = 0,
                bytes = 0, totalBytes = 0, detail = "",
                conflicts = emptyList()) }
            run.future = executor.submit { execute(run, record, approval, onFinished) }
            return true
        }
    }

    private fun execute(run: Run, record: SyncRecord, approval: String?, onFinished: () -> Unit) {
        run.runnerThread = Thread.currentThread()
        var baseline = record.baseline
        var lastProgress = 0L
        var recoveryRequired = false
        var networkWatch: AutoCloseable? = null
        val callbacks = object : SyncCallbacks {
            override fun checkCancelled() {
                if (run.cancelled.get() || Thread.currentThread().isInterrupted) throw InterruptedIOException()
                val currentTask = currentTask(run.id) ?: record.task
                if (!notificationsAllowed(application) ||
                    (!run.manual && !currentTask.isBackgroundEnabled(backgroundEnabled))) throw InterruptedIOException()
                if (run.mobileDataBlocked || SyncNetworkPolicy.blocked(application, currentTask, blockMobileTwoWay)) {
                    run.mobileDataBlocked = true
                    throw InterruptedIOException()
                }
            }
            override fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long) {
                checkCancelled()
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastProgress < 250 && (total == 0 || completed != total)) return
                lastProgress = now
                synchronized(lock) {
                    checkCancelled()
                    mutateLocked(run.id) { it.copy(status = status, completed = completed, total = total,
                        bytes = bytes, totalBytes = totalBytes) }
                }
                if (!run.manual) SyncNotifications.backgroundProgress(application, records.value.find { it.task.id == run.id })
            }
            override fun onOperation(operation: SyncOperation) {
                synchronized(lock) { logLocked(run.id, "${operation.kind.name}_${operation.side.name}", operation.relativePath) }
            }
            override fun onCheckpoint(nextBaseline: Map<String, SyncEntry>) {
                synchronized(lock) {
                    // A successfully completed mutation must be recorded even when cancellation
                    // arrives just afterwards. Removing a task, however, must not recreate history.
                    if (repository.list().any { it.task.id == run.id }) {
                        repository.checkpoint(run.id, baseline, nextBaseline)
                        baseline = nextBaseline.toMap()
                    }
                }
            }
        }
        try {
            if (record.task.mode == SyncMode.TWO_WAY && SyncNetworkPolicy.usesRemoteStorage(record.task)) {
                networkWatch = SyncNetworkPolicy.watch(application) {
                    synchronized(lock) {
                        val currentTask = currentTaskLocked(run.id)
                        if (runs[run.id] === run && run.runnerThread != null && currentTask != null &&
                            SyncNetworkPolicy.blocked(application, currentTask, repository.blockMobileTwoWay)) {
                            run.blockMobileData()
                        }
                    }
                }
            }
            callbacks.checkCancelled()
            synchronized(lock) {
                callbacks.checkCancelled()
                // Queued tasks that lose their execution window have not actually run.
                mutateLocked(run.id) { it.copy(lastRunMillis = System.currentTimeMillis()) }
                logLocked(run.id, "STARTED")
            }
            // Root validation can wait on a remote server before the scanner reports progress.
            if (!run.manual) SyncNotifications.backgroundProgress(application, records.value.find { it.task.id == run.id })
            val transferControl = SyncBandwidthLimiter({ bandwidthLimitMbps }, callbacks::checkCancelled)
            val result = NetworkTransferContext.withControl(transferControl) {
                SyncRunner.run(Paths.get(URI(record.task.leftUri)), Paths.get(URI(record.task.rightUri)),
                    record.task.mode, baseline, approval, callbacks)
            }
            recoveryRequired = result.detail == "recovery_required"
            callbacks.onCheckpoint(result.baseline)
            synchronized(lock) {
                if (run.cancelled.get()) throw InterruptedIOException()
                val networkDeferred = run.mobileDataBlocked && SyncNetworkPolicy.canDeferResult(result)
                mutateLocked(run.id) { it.copy(status = if (networkDeferred) SyncStatus.IDLE else result.status,
                    detail = if (networkDeferred) "mobile_data" else result.detail,
                    lastRunMillis = if (networkDeferred) 0 else it.lastRunMillis,
                    initialized = result.status == SyncStatus.COMPLETE || it.initialized,
                    pendingDeletes = if (result.status == SyncStatus.DELETION_REVIEW)
                        result.plan.operations.filter { op -> op.kind == SyncOperationKind.DELETE }
                            .map { op -> "${op.side.name}: ${op.relativePath}" } else emptyList(),
                    pendingPlanFingerprint = if (result.status == SyncStatus.DELETION_REVIEW) result.plan.fingerprint else null,
                    conflicts = result.plan.conflicts) }
                logLocked(run.id, if (recoveryRequired) "RECOVERY_REQUIRED" else if (networkDeferred)
                    "MOBILE_DATA_BLOCKED" else result.status.name)
            }
            SyncNotifications.attention(application, records.value.find { it.task.id == run.id })
        } catch (_: InterruptedIOException) {
            synchronized(lock) {
                val networkDeferred = run.mobileDataBlocked && !run.cancelled.get() && !recoveryRequired
                mutateLocked(run.id) { it.copy(status = if (networkDeferred || (!recoveryRequired && run.retryAllowed && it.task.enabled))
                    SyncStatus.IDLE else SyncStatus.PAUSED, detail = if (recoveryRequired) "recovery_required"
                    else if (networkDeferred) "mobile_data" else "interrupted",
                    lastRunMillis = if (networkDeferred) 0 else it.lastRunMillis) }
                logLocked(run.id, if (recoveryRequired) "RECOVERY_REQUIRED" else if (networkDeferred)
                    "MOBILE_DATA_BLOCKED" else "INTERRUPTED")
            }
            if (recoveryRequired) SyncNotifications.attention(application, records.value.find { it.task.id == run.id })
        } catch (_: Exception) {
            synchronized(lock) {
                mutateLocked(run.id) { it.copy(status = if (recoveryRequired) SyncStatus.PAUSED else if (run.cancelled.get()) {
                    if (run.retryAllowed && it.task.enabled) SyncStatus.IDLE else SyncStatus.PAUSED
                } else SyncStatus.ERROR,
                    detail = if (recoveryRequired) "recovery_required" else "io_error") }
                logLocked(run.id, if (recoveryRequired) "RECOVERY_REQUIRED" else if (run.cancelled.get()) "INTERRUPTED" else "ERROR")
            }
            SyncNotifications.attention(application, records.value.find { it.task.id == run.id })
        } finally {
            networkWatch?.let { runCatching { it.close() } }
            SyncNotifications.clearProgress(application, run.id)
            synchronized(lock) {
                run.runnerThread = null
                runs.remove(run.id)
                SyncNotifications.attention(application, records.value.find { it.task.id == run.id }, allowResume = true)
                // Serialize retirement with callbacks: an old watch must not interrupt the next run.
                Thread.interrupted()
            }
            handler.post(onFinished)
        }
    }

    private fun cancelLocked(id: String) { runs[id]?.cancel() }
    private fun mutateLocked(id: String, transform: (SyncRecord) -> SyncRecord) {
        repository.list().find { it.task.id == id }?.let { repository.update(transform(it)) }
        publishLocked()
    }
    private fun publishLocked() { mutableRecords.value = repository.list() }
    private fun publishSettingsLocked() {
        mutableSettings.value = SyncSettings(repository.backgroundEnabled, repository.blockMobileTwoWay)
    }
    private fun currentTask(id: String): SyncTask? = synchronized(lock) { currentTaskLocked(id) }
    private fun currentTaskLocked(id: String): SyncTask? = currentRecordLocked(id)?.task
    private fun currentRecordLocked(id: String): SyncRecord? = mutableRecords.value.find { it.task.id == id }
    private fun logLocked(id: String, event: String, path: String = "") {
        if (repository.list().find { it.task.id == id }?.task?.logEnabled == true) repository.appendLog(id, event, path)
    }

    private class Run(val id: String, val manual: Boolean) {
        val cancelled = AtomicBoolean()
        var future: Future<*>? = null
        private val cancellation = SyncCancellationPolicy()
        val retryAllowed: Boolean get() = cancellation.retryAllowed
        fun cancel(retryAllowed: Boolean = false) {
            // User pauses dominate any later OS stop/background-consent cancellation.
            cancellation.cancel(retryAllowed)
            cancelled.set(true)
            // Do not cancel a queued Future: its finally callback releases its service/job lifetime.
            runnerThread?.interrupt()
        }
        @Volatile var runnerThread: Thread? = null
        @Volatile var mobileDataBlocked = false
        fun blockMobileData() {
            mobileDataBlocked = true
            runnerThread?.interrupt()
        }
    }
}
