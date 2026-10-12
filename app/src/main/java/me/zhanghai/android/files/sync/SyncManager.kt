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
import java.io.IOException
import java.io.File
import java.net.URI
import org.json.JSONObject
import java.util.UUID
import java.util.Locale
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
    private var cachedBandwidthLimitMbps: Int? = null
    internal val isInitialized: Boolean get() = synchronized(lock) { initialized }

    val backgroundEnabled: Boolean get() = synchronized(lock) { repository.backgroundEnabled }
    val blockMobileTwoWay: Boolean get() = synchronized(lock) { repository.blockMobileTwoWay }
    val bandwidthLimitMbps: Int get() = synchronized(lock) {
        cachedBandwidthLimitMbps ?: repository.bandwidthLimitMbps.also { cachedBandwidthLimitMbps = it }
    }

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
        synchronized(lock) {
            repository.bandwidthLimitMbps = limit
            cachedBandwidthLimitMbps = limit
        }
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
                cachedBandwidthLimitMbps = null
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
            if (!enabled) cancelLocked(id, "task_disabled")
            mutateLocked(id) {
                // Enabling a task must not silently grant a deletion approval or resolve a conflict.
                val needsReview = it.status in setOf(SyncStatus.CONFLICT, SyncStatus.DELETION_REVIEW) ||
                    (it.status == SyncStatus.PAUSED && it.detail in setOf("recovery_required", "plan_changed"))
                val status = if (needsReview) it.status else if (!enabled) SyncStatus.PAUSED
                    else if (it.status == SyncStatus.PAUSED) SyncStatus.IDLE else it.status
                it.copy(task = it.task.copy(enabled = enabled), status = status,
                    estimatedRemainingMillis = null)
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
            if (!effectiveBackground) runs[id]?.takeIf { !it.manual }?.let {
                it.stopReason = "scheduled_cancelled"
                it.cancel(retryAllowed = true)
            }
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
        synchronized(lock) {
            mutateLocked(id) { it.copy(task = it.task.copy(logEnabled = enabled)) }
            if (!enabled) runs[id]?.let { run ->
                run.logBuffer?.discard()
            }
        }
    }

    fun deleteTask(id: String) {
        synchronized(lock) {
            cancelLocked(id, "task_deleted")
            runs[id]?.let { run -> run.logBuffer?.discard(); run.logBuffer = null }
            repository.remove(id)
            publishLocked()
        }
        SyncNotifications.clearAttention(application, id)
        SyncNotifications.clearPaused(application, id)
        reschedule(application)
    }

    internal fun clearComparisonCache(id: String): Boolean = synchronized(lock) {
        if (id in runs || currentRecordLocked(id) == null) return@synchronized false
        repository.clearDigestCache(id)
    }

    fun pause(id: String) {
        synchronized(lock) {
            runs[id]?.stopReason = "user_pause"
            cancelLocked(id, "user_pause")
            mutateLocked(id) { it.copy(status = SyncStatus.PAUSED, estimatedRemainingMillis = null) }
            if (id !in runs) logLocked(id, "PAUSED", details = SyncLogData.encode("reason" to "user_pause"))
        }
    }

    /** A notification Pause can only cancel the still-active scan/transfer it was created for. */
    internal fun pauseFromNotification(id: String): Boolean = synchronized(lock) {
        if (!initialized || StartupRecovery.shouldRecover) return@synchronized false
        val run = runs[id] ?: return@synchronized false
        val record = currentRecordLocked(id) ?: return@synchronized false
        if (record.status !in setOf(SyncStatus.SCANNING, SyncStatus.SYNCING)) return@synchronized false
        run.stopReason = "notification_pause"
        run.cancel()
        mutateLocked(id) { it.copy(status = SyncStatus.PAUSED, detail = "pausing",
            estimatedRemainingMillis = null) }
        true
    }

    fun logs(id: String): List<SyncLog> = synchronized(lock) { repository.logs(id) }
    /** Returns the captured snapshots for a paused conflict, loading them only when requested. */
    fun comparison(id: String): SyncComparison? = synchronized(lock) { repository.comparison(id) }

    /** Builds a no-write preview against the persisted comparison. A missing or stale comparison returns null. */
    fun prepareResolution(id: String, resolution: SyncResolution): SyncPlan? = synchronized(lock) {
        val record = repository.get(id) ?: return@synchronized null
        if (record.status != SyncStatus.CONFLICT) return@synchronized null
        val comparison = repository.comparison(id) ?: return@synchronized null
        if (resolution.comparisonFingerprint != comparison.originalPlanFingerprint) return@synchronized null
        SyncPlanner.resolve(record.task.mode, comparison.left, comparison.right, comparison.baseline,
            resolution, comparison.identity)
    }

    /** Atomically records a one-time resolution approval only while the reviewed conflict is current. */
    fun approveResolution(id: String, resolution: SyncResolution, planFingerprint: String): Boolean =
        synchronized(lock) {
            if (id in runs) return@synchronized false
            val record = repository.get(id) ?: return@synchronized false
            if (record.status != SyncStatus.CONFLICT) return@synchronized false
            val comparison = repository.comparison(id) ?: return@synchronized false
            if (resolution.comparisonFingerprint != comparison.originalPlanFingerprint) return@synchronized false
            val preview = SyncPlanner.resolve(record.task.mode, comparison.left, comparison.right,
                comparison.baseline, resolution, comparison.identity)
            if (preview.fingerprint != planFingerprint) return@synchronized false
            mutateLocked(id) { it.copy(pendingResolution = resolution,
                pendingPlanFingerprint = preview.fingerprint) }
            true
        }

    fun flushLogs(id: String) = synchronized(lock) {
        val run = runs[id] ?: return@synchronized
        if (!loggingEnabledLocked(id)) discardRunLogLocked(run)
        else flushRunLogLocked(run)
    }
    fun clearLogs(id: String) = synchronized(lock) {
        try {
            repository.clearLogs(id)
        } catch (_: Exception) {
            // Log storage is optional; a logging failure must not affect a sync run.
        }
        runs[id]?.logBuffer?.discard()
    }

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
                    if (SyncSchedulePolicy.shouldCancelScheduledRun(task, enabled)) {
                        run.stopReason = "scheduled_cancelled"
                        run.cancel(retryAllowed = true)
                    }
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
        synchronized(lock) {
            ids.forEach { id -> runs[id]?.takeIf { !it.manual }?.let {
                it.stopReason = "scheduled_cancelled"
                it.cancel(retryAllowed = true)
            } }
        }
    }

    internal fun cancelManual() {
        synchronized(lock) { runs.values.filter { it.manual }.forEach {
            if (it.stopReason == null) it.stopReason = "service_stopped"
            it.cancel()
        } }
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
            val resolution = if (manual && approval != null && approval == record.pendingPlanFingerprint) {
                record.pendingResolution
            } else null
            if (SyncNetworkPolicy.blocked(application, record.task, repository.blockMobileTwoWay)) {
                // Keep deletion/conflict review intact when no execution has taken place.
                mutateLocked(id, SyncNetworkPolicy::deferredBeforeStart)
                if (record.detail != "mobile_data") logLocked(id, "MOBILE_DATA_BLOCKED")
                return false
            }
            val run = Run(id, manual)
            runs[id] = run
            if (resolution != null) repository.clearDigestCache(id)
            SyncNotifications.clearPaused(application, id)
            mutateLocked(id) { it.copy(status = SyncStatus.SCANNING, completed = 0, total = 0,
                bytes = 0, totalBytes = 0, detail = "",
                scanProgress = null,
                estimatedRemainingMillis = null,
                conflicts = emptyList(), pendingResolution = null, pendingPlanFingerprint = null) }
            run.future = executor.submit { execute(run, record, approval, resolution, onFinished) }
            return true
        }
    }

    private fun execute(run: Run, record: SyncRecord, approval: String?, resolution: SyncResolution?,
        onFinished: () -> Unit) {
        run.runnerThread = Thread.currentThread()
        val digestCacheStates = mutableMapOf<SyncSide, SyncDigestCacheState>()
        var baseline = record.baseline
        var lastProgress = 0L
        var recoveryRequired = false
        var networkWatch: AutoCloseable? = null
        val cancellationCheck = SyncCancellationCheck(
            isImmediatelyCancelled = {
                run.cancelled.get() || Thread.currentThread().isInterrupted || run.mobileDataBlocked
            },
            checkPolicy = {
                val currentTask = currentTask(run.id) ?: record.task
                val currentSettings = settings.value
                if (!notificationsAllowed(application) || (!run.manual &&
                        !currentTask.isBackgroundEnabled(currentSettings.backgroundEnabled))) {
                    throw InterruptedIOException()
                }
                if (SyncNetworkPolicy.blocked(application, currentTask, currentSettings.blockMobileTwoWay)) {
                    run.mobileDataBlocked = true
                    throw InterruptedIOException()
                }
            }
        )
        val callbacks = object : SyncCallbacks {
            override val loggingEnabled: Boolean
                get() = synchronized(lock) { loggingEnabledLocked(run.id) }

            override fun checkCancelled() = cancellationCheck.check()
            override fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long) {
                checkCancelled()
                if (status == SyncStatus.SCANNING && run.hasStructuredScanProgress) return
                val clearScanProgress = status != SyncStatus.SCANNING && run.scanProgress != null
                if (status != SyncStatus.SCANNING) {
                    run.progressCompleted = completed
                    run.progressTotal = total
                    run.bytes = bytes
                    run.totalBytes = totalBytes
                    run.scanProgress = null
                }
                val now = android.os.SystemClock.elapsedRealtime()
                if (!clearScanProgress && now - lastProgress < 250 &&
                    (status == SyncStatus.SCANNING || total == 0 || completed != total)) return
                lastProgress = now
                val estimatedRemainingMillis = when (status) {
                    SyncStatus.SYNCING -> run.timeEstimator.updateTransfer(completed, total, bytes, totalBytes, now)
                    else -> {
                        run.timeEstimator.reset()
                        null
                    }
                }
                synchronized(lock) {
                    cancellationCheck.checkImmediate()
                    mutateLocked(run.id) { it.copy(status = status, completed = completed, total = total,
                        bytes = bytes, totalBytes = totalBytes,
                        scanProgress = if (status == SyncStatus.SCANNING) it.scanProgress else null,
                        estimatedRemainingMillis = estimatedRemainingMillis) }
                }
                if (!run.manual) SyncNotifications.backgroundProgress(application, records.value.find { it.task.id == run.id })
            }
            override fun onScanProgress(progress: SyncScanProgress) {
                checkCancelled()
                val previous = run.scanProgress
                run.scanProgress = progress
                run.hasStructuredScanProgress = true
                val stageName = if (progress.finalCheck) "recheck" else "scan"
                run.currentStage = "${stageName}_${progress.side?.name?.lowercase(Locale.ROOT) ?: "discovering"}"
                run.currentSide = progress.side
                val complete = progress.finished && progress.stage == SyncScanStage.CHECKING &&
                    progress.totalEntries != null && progress.completedEntries >= progress.totalEntries &&
                    progress.totalBytes != null && progress.checkedBytes >= progress.totalBytes
                val transitioned = previous == null || previous.stage != progress.stage ||
                    previous.side != progress.side || previous.finalCheck != progress.finalCheck
                val now = android.os.SystemClock.elapsedRealtime()
                if (!transitioned && !complete && now - run.lastScanProgressAt < 250) return
                run.lastScanProgressAt = now
                val estimatedRemainingMillis = run.timeEstimator.updateScan(progress, now)
                synchronized(lock) {
                    cancellationCheck.checkImmediate()
                    mutateLocked(run.id) { it.copy(status = SyncStatus.SCANNING, scanProgress = progress,
                        estimatedRemainingMillis = estimatedRemainingMillis) }
                }
                if (!run.manual) SyncNotifications.backgroundProgress(application, records.value.find { it.task.id == run.id })
            }
            override fun onOperation(operation: SyncOperation) = onOperation(operation, 0)
            override fun onOperation(operation: SyncOperation, elapsedMillis: Long) {
                synchronized(lock) {
                    run.completedOperations++
                    if (loggingEnabledLocked(run.id)) {
                        appendOperationLogLocked(run, operation, elapsedMillis)
                    }
                }
            }
            override fun onLog(event: String, relativePath: String, details: String, flush: Boolean) {
                synchronized(lock) {
                    if (loggingEnabledLocked(run.id)) {
                        if (relativePath.isNotBlank()) run.currentPath = relativePath
                        val json = SyncLogData.parse(details)
                        if (event == "PHASE" || event == "SNAPSHOT") {
                            run.currentStage = json?.optString("stage")?.takeIf(String::isNotBlank) ?: run.currentStage
                            run.currentSide = json?.optString("side")?.takeIf(String::isNotBlank)
                                ?.let { runCatching { SyncSide.valueOf(it) }.getOrNull() }
                        }
                        appendRunLogLocked(run, event, relativePath, details, flush = flush)
                    } else discardRunLogLocked(run)
                }
            }
            override fun onScanCache(side: SyncSide, state: SyncDigestCacheState) {
                val taskStillExists = synchronized(lock) { currentRecordLocked(run.id) != null }
                if (!taskStillExists) return
                val saved = runCatching {
                    repository.saveDigestCache(run.id, side, digestCacheStates[side], state) {
                        run.cancelled.get() || Thread.currentThread().isInterrupted || run.mobileDataBlocked
                    }
                }.getOrDefault(false)
                if (saved) digestCacheStates[side] = state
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
            run.startedAtMillis = System.currentTimeMillis()
            run.startedNanos = System.nanoTime()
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
                cancellationCheck.checkImmediate()
                // Queued tasks that lose their execution window have not actually run.
                mutateLocked(run.id) { it.copy(lastRunMillis = System.currentTimeMillis()) }
                appendRunLogLocked(run, "STARTED", details = SyncLogData.encode(
                    "trigger" to if (run.manual) "manual" else "scheduled",
                    "mode" to record.task.mode.name
                ), flush = true)
            }
            // Root validation can wait on a remote server before the scanner reports progress.
            if (!run.manual) SyncNotifications.backgroundProgress(application, records.value.find { it.task.id == run.id })
            val transferControl = SyncBandwidthLimiter({ bandwidthLimitMbps }, callbacks::checkCancelled)
            digestCacheStates.putAll(runCatching {
                repository.loadDigestCaches(run.id) {
                    run.cancelled.get() || Thread.currentThread().isInterrupted || run.mobileDataBlocked
                }
            }.getOrDefault(emptyMap()))
            val result = NetworkTransferContext.withControl(transferControl) {
                SyncRunner.run(Paths.get(URI(record.task.leftUri)), Paths.get(URI(record.task.rightUri)),
                    record.task.mode, baseline, approval, callbacks, digestCacheStates.toMap(), resolution)
            }
            recoveryRequired = result.detail == "recovery_required"
            callbacks.onCheckpoint(result.baseline)
            synchronized(lock) {
                if (run.cancelled.get()) throw InterruptedIOException()
                val networkDeferred = run.mobileDataBlocked && SyncNetworkPolicy.canDeferResult(result)
                if (!networkDeferred && result.status == SyncStatus.CONFLICT && result.comparison != null) {
                    repository.saveComparison(run.id, result.comparison)
                } else {
                    repository.clearComparison(run.id)
                }
                run.progressTotal = result.plan.operations.size
                run.failure = result.failure
                run.terminalEvent = if (networkDeferred) "MOBILE_DATA_BLOCKED" else result.status.name
                run.terminalReason = if (networkDeferred) "mobile_data" else result.detail.ifBlank {
                    when (result.status) {
                        SyncStatus.COMPLETE -> "completed"
                        SyncStatus.CONFLICT -> "conflict"
                        SyncStatus.DELETION_REVIEW -> "deletion_review"
                        SyncStatus.PAUSED -> "interrupted"
                        SyncStatus.ERROR -> "error"
                        else -> result.status.name.lowercase(Locale.ROOT)
                    }
                }
                mutateLocked(run.id) { it.copy(status = if (networkDeferred) SyncStatus.IDLE else result.status,
                    detail = if (networkDeferred) "mobile_data" else result.detail,
                    estimatedRemainingMillis = null,
                    lastRunMillis = if (networkDeferred) 0 else it.lastRunMillis,
                    initialized = result.status == SyncStatus.COMPLETE || it.initialized,
                    pendingDeletes = if (result.status == SyncStatus.DELETION_REVIEW)
                        result.plan.operations.filter { op -> op.kind == SyncOperationKind.DELETE }
                            .map { op -> "${op.side.name}: ${op.relativePath}" } else emptyList(),
                    pendingPlanFingerprint = if (result.status == SyncStatus.DELETION_REVIEW ||
                        result.status == SyncStatus.CONFLICT) result.plan.fingerprint else null,
                    conflicts = result.plan.conflicts, pendingResolution = null) }
            }
            SyncNotifications.attention(application, records.value.find { it.task.id == run.id })
        } catch (_: InterruptedIOException) {
            synchronized(lock) {
                val networkDeferred = run.mobileDataBlocked && !run.cancelled.get() && !recoveryRequired
                run.terminalEvent = if (recoveryRequired) "RECOVERY_REQUIRED" else if (networkDeferred)
                    "MOBILE_DATA_BLOCKED" else "INTERRUPTED"
                run.terminalReason = run.stopReason ?: when {
                    recoveryRequired -> "recovery_required"
                    networkDeferred -> "mobile_data"
                    else -> "interrupted"
                }
                mutateLocked(run.id) { it.copy(status = if (networkDeferred || (!recoveryRequired && run.retryAllowed && it.task.enabled))
                    SyncStatus.IDLE else SyncStatus.PAUSED, detail = if (recoveryRequired) "recovery_required"
                    else if (networkDeferred) "mobile_data" else "interrupted",
                    estimatedRemainingMillis = null,
                    lastRunMillis = if (networkDeferred) 0 else it.lastRunMillis) }
            }
            if (recoveryRequired) SyncNotifications.attention(application, records.value.find { it.task.id == run.id })
        } catch (exception: Exception) {
            synchronized(lock) {
                run.terminalEvent = if (recoveryRequired) "RECOVERY_REQUIRED" else if (run.cancelled.get())
                    "INTERRUPTED" else "ERROR"
                run.terminalReason = run.stopReason ?: if (recoveryRequired) "recovery_required" else
                    if (run.cancelled.get()) "interrupted" else "error"
                run.failure = SyncFailureDiagnostic.from(exception, run.currentStage,
                    run.currentSide, run.currentPath)
                mutateLocked(run.id) { it.copy(status = if (recoveryRequired) SyncStatus.PAUSED else if (run.cancelled.get()) {
                    if (run.retryAllowed && it.task.enabled) SyncStatus.IDLE else SyncStatus.PAUSED
                } else SyncStatus.ERROR,
                    estimatedRemainingMillis = null,
                    detail = if (recoveryRequired) "recovery_required" else "io_error") }
            }
            SyncNotifications.attention(application, records.value.find { it.task.id == run.id })
        } finally {
            networkWatch?.let { runCatching { it.close() } }
            SyncNotifications.clearProgress(application, run.id)
            synchronized(lock) {
                run.runnerThread = null
                runs.remove(run.id)
                finishRunLogLocked(run)
                SyncNotifications.attention(application, records.value.find { it.task.id == run.id }, allowResume = true)
                // Serialize retirement with callbacks: an old watch must not interrupt the next run.
                Thread.interrupted()
            }
            handler.post(onFinished)
        }
    }

    private fun cancelLocked(id: String, reason: String = "cancelled") {
        runs[id]?.let { run ->
            if (run.stopReason == null) run.stopReason = reason
            run.cancel()
        }
    }
    private fun mutateLocked(id: String, transform: (SyncRecord) -> SyncRecord) {
        repository.list().find { it.task.id == id }?.let { repository.update(transform(it)) }
        publishLocked()
    }
    private fun publishLocked() { mutableRecords.value = repository.list() }
    private fun publishSettingsLocked() {
        cachedBandwidthLimitMbps = repository.bandwidthLimitMbps
        mutableSettings.value = SyncSettings(repository.backgroundEnabled, repository.blockMobileTwoWay)
    }
    private fun currentTask(id: String): SyncTask? = synchronized(lock) { currentTaskLocked(id) }
    private fun currentTaskLocked(id: String): SyncTask? = currentRecordLocked(id)?.task
    private fun currentRecordLocked(id: String): SyncRecord? = mutableRecords.value.find { it.task.id == id }
    private fun loggingEnabledLocked(id: String): Boolean = currentRecordLocked(id)?.task?.logEnabled == true

    private fun logLocked(id: String, event: String, path: String = "", details: String = "") {
        if (!loggingEnabledLocked(id)) return
        runCatching { repository.appendLog(id, event, path, details) }
    }

    private fun appendRunLogLocked(
        run: Run,
        event: String,
        path: String = "",
        details: String = "",
        operation: Boolean = false,
        flush: Boolean = false
    ) {
        if (!loggingEnabledLocked(run.id)) {
            discardRunLogLocked(run)
            return
        }
        val json = SyncLogData.parse(details) ?: JSONObject()
        json.put("run", run.runId)
        json.put("trigger", if (run.manual) "manual" else "scheduled")
        currentRecordLocked(run.id)?.let { json.put("mode", it.task.mode.name) }
        json.optString("stage").takeIf(String::isNotBlank)?.let { run.currentStage = it }
        json.optString("side").takeIf(String::isNotBlank)?.let {
            run.currentSide = runCatching { SyncSide.valueOf(it) }.getOrNull()
        }
        run.logBuffer = run.logBuffer ?: SyncLogBuffer(run.runId, System.currentTimeMillis())
        persistRunLogsLocked(run, run.logBuffer!!.add(event, path, json.toString(),
            operation = operation, flush = flush))
    }

    private fun appendOperationLogLocked(run: Run, operation: SyncOperation, elapsedMillis: Long) {
        if (!loggingEnabledLocked(run.id)) {
            discardRunLogLocked(run)
            return
        }
        val buffer = run.logBuffer ?: SyncLogBuffer(run.runId, System.currentTimeMillis()).also { run.logBuffer = it }
        persistRunLogsLocked(run, buffer.addOperation("OPERATION", operation.relativePath) {
            val details = SyncLogData.parse(operationLogDetails(operation, elapsedMillis)) ?: JSONObject()
            details.put("run", run.runId)
            details.put("trigger", if (run.manual) "manual" else "scheduled")
            currentRecordLocked(run.id)?.let { details.put("mode", it.task.mode.name) }
            details.toString()
        })
    }

    private fun finishRunLogLocked(run: Run) {
        if (!loggingEnabledLocked(run.id)) {
            discardRunLogLocked(run)
            return
        }
        val failure = run.failure
        if (failure != null) appendRunLogLocked(run, "FAILURE", failure.relativePath, failure.toJson(), flush = true)
        val elapsedMillis = if (run.startedNanos == 0L) 0L
            else (System.nanoTime() - run.startedNanos).coerceAtLeast(0) / 1_000_000
        val event = run.terminalEvent ?: currentRecordLocked(run.id)?.status?.name ?: "ERROR"
        val reason = run.terminalReason ?: when (event) {
            "COMPLETE" -> "completed"
            "CONFLICT" -> "conflict"
            "DELETION_REVIEW" -> "deletion_review"
            "ERROR" -> "error"
            "RECOVERY_REQUIRED" -> "recovery_required"
            else -> currentRecordLocked(run.id)?.detail?.takeIf(String::isNotBlank) ?: "interrupted"
        }
        val details = SyncLogData.encode(
            "run" to run.runId,
            "trigger" to if (run.manual) "manual" else "scheduled",
            "mode" to currentRecordLocked(run.id)?.task?.mode?.name,
            "completed" to run.completedOperations,
            "total" to run.progressTotal,
            "bytes" to run.bytes,
            "totalBytes" to run.totalBytes,
            "elapsedMillis" to elapsedMillis,
            "reason" to reason
        )
        run.logBuffer = run.logBuffer ?: SyncLogBuffer(run.runId, System.currentTimeMillis())
        persistRunLogsLocked(run, run.logBuffer!!.finish(event, details = details))
        run.logBuffer = null
    }

    private fun flushRunLogLocked(run: Run) {
        val buffer = run.logBuffer ?: return
        persistRunLogsLocked(run, buffer.drainPending())
    }

    private fun persistRunLogsLocked(run: Run, logs: List<SyncLog>) {
        if (logs.isEmpty()) return
        if (!loggingEnabledLocked(run.id)) {
            discardRunLogLocked(run)
            return
        }
        runCatching { repository.appendLogs(run.id, logs) }
    }

    private fun discardRunLogLocked(run: Run) {
        run.logBuffer?.discard()
    }

    private fun operationLogDetails(operation: SyncOperation, elapsedMillis: Long): String = SyncLogData.encode(
        "kind" to operation.kind.name,
        "source" to operation.sourceSide?.name,
        "target" to operation.side.name,
        "overwrite" to (operation.kind == SyncOperationKind.COPY && operation.expectedTarget != null),
        "size" to (operation.expectedSource?.size ?: operation.expectedTarget?.size ?: 0L),
        "elapsedMillis" to elapsedMillis
    )

    private class Run(val id: String, val manual: Boolean) {
        val runId: String = UUID.randomUUID().toString().take(8)
        val cancelled = AtomicBoolean()
        val timeEstimator = SyncTimeEstimator()
        var future: Future<*>? = null
        var logBuffer: SyncLogBuffer? = null
        var startedAtMillis = 0L
        var startedNanos = 0L
        var completedOperations = 0
        var progressCompleted = 0
        var progressTotal = 0
        var bytes = 0L
        var totalBytes = 0L
        @Volatile var scanProgress: SyncScanProgress? = null
        @Volatile var hasStructuredScanProgress = false
        @Volatile var lastScanProgressAt = 0L
        var currentStage = "validation"
        var currentSide: SyncSide? = null
        var currentPath = ""
        var failure: SyncFailureDiagnostic? = null
        var terminalEvent: String? = null
        var terminalReason: String? = null
        var stopReason: String? = null
        private val cancellation = SyncCancellationPolicy()
        val retryAllowed: Boolean get() = cancellation.retryAllowed
        fun cancel(retryAllowed: Boolean = false) {
            cancellation.cancel(retryAllowed)
            cancelled.set(true)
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
