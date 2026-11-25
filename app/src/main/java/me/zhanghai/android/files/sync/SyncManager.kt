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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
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

internal class SyncRecoveryStopSignal {
    @Volatile
    var isStopped: Boolean = false
        private set

    fun stop() {
        isStopped = true
    }

    fun check() {
        if (isStopped || Thread.currentThread().isInterrupted) throw InterruptedIOException()
    }
}

internal class SyncRecoveryBusyException(val taskId: String) :
    IllegalStateException("Sync task is busy")

internal class SyncRecoveryMutationCallbacks(
    private val cancellationCheck: () -> Unit,
    private val progressCallback: (SyncStatus, Int, Int, Long, Long) -> Unit,
    private val journalCallback: (SyncRecoveryJournal) -> Unit,
    private val finishedCallback: (String) -> Unit
) : SyncCallbacks {
    override fun checkCancelled() = cancellationCheck()
    override fun onProgress(status: SyncStatus, completed: Int, total: Int,
        bytes: Long, totalBytes: Long) = progressCallback(status, completed, total, bytes, totalBytes)
    override fun onOperation(operation: SyncOperation) = Unit
    override fun onCheckpoint(baseline: Map<String, SyncEntry>) = Unit
    override fun onRecoveryJournal(journal: SyncRecoveryJournal) = journalCallback(journal)
    override fun onRecoveryFinished(id: String) = finishedCallback(id)
}

/** Serializes all sync tasks, including manual and scheduled runs. */
object SyncManager {
    private val lock = Any()
    private val repository by lazy { SyncRepository(application) }
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "FolderSync").apply { isDaemon = true }
    }
    private val handler = Handler(Looper.getMainLooper())
    private val runs = mutableMapOf<String, Run>()
    private val previews = mutableSetOf<String>()
    private val recoveryTasks = mutableSetOf<String>()
    private val recoveryTaskOwners = mutableMapOf<String, Any>()
    private val recoveryRequests = mutableMapOf<String, RecoveryRequest>()
    private val mutableRecords = MutableStateFlow<List<SyncRecord>>(emptyList())
    val records: StateFlow<List<SyncRecord>> = mutableRecords
    private val mutableBusyTaskIds = MutableStateFlow<Set<String>>(emptySet())
    val busyTaskIds: StateFlow<Set<String>> = mutableBusyTaskIds
    private val mutableSettings = MutableStateFlow(SyncSettings())
    val settings: StateFlow<SyncSettings> = mutableSettings
    private var initialized = false
    private var cachedBandwidthLimitMbps: Int? = null
    internal val isInitialized: Boolean get() = synchronized(lock) { initialized }

    private class RecoveryRequest(
        val token: String,
        val id: String,
        val owner: Any,
        val mutating: Boolean,
        val enqueue: () -> Unit,
        val failBeforeStart: (Throwable) -> Unit,
        val releaseReservation: () -> Unit,
        val stopSignal: SyncRecoveryStopSignal
    ) {
        var accepted = false
        var workerStarted = false
        var workerThread: Thread? = null
        var onServiceFinished: (() -> Unit)? = null
    }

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
                restoreRecoveryStateLocked()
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
        intervalMinutes: Int = 15, logEnabled: Boolean = true,
        scheduleAnchorOverride: Boolean = false, scheduleAnchorMillis: Long? = null
    ) {
        require(SyncIntervals.isValid(intervalMinutes))
        require(SyncSchedulePolicy.isValidAnchor(scheduleAnchorMillis))
        require(scheduleAnchorOverride || scheduleAnchorMillis == null)
        SyncRunner.validateRoots(left, right)
        synchronized(lock) {
            val leftUri = left.toAbsolutePath().normalize().toUri().toString()
            val rightUri = right.toAbsolutePath().normalize().toUri().toString()
            require(repository.list().none { it.task.leftUri == leftUri && it.task.rightUri == rightUri })
            repository.insert(SyncRecord(SyncTask(UUID.randomUUID().toString(),
                name.ifBlank { "Sync" }, leftUri, rightUri, mode,
                intervalMinutes = intervalMinutes, logEnabled = logEnabled,
                scheduleAnchorOverride = scheduleAnchorOverride,
                scheduleAnchorMillis = scheduleAnchorMillis)))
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
                val status = if (needsReview) it.status else if (!enabled &&
                        it.status in setOf(SyncStatus.SCANNING, SyncStatus.SYNCING)) SyncStatus.PAUSED
                    else if (enabled && it.status == SyncStatus.PAUSED) SyncStatus.IDLE else it.status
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

    fun setTaskIntervalMinutes(id: String, minutes: Int): Boolean = synchronized(lock) {
        require(SyncIntervals.isValid(minutes))
        val record = currentRecordLocked(id) ?: return@synchronized false
        if (record.task.intervalMinutes == minutes) return@synchronized true
        // Keep accepted runs intact and update the latest record rather than a UI snapshot.
        mutateLocked(id) { it.copy(task = it.task.copy(intervalMinutes = minutes)) }
        if (!reschedule(application)) {
            mutateLocked(id) { it.copy(task = it.task.copy(intervalMinutes = record.task.intervalMinutes)) }
            return@synchronized false
        }
        true
    }

    fun setTaskScheduleAnchor(id: String, `override`: Boolean, anchorMillis: Long?): Boolean =
        synchronized(lock) {
            require(SyncSchedulePolicy.isValidAnchor(anchorMillis))
            require(`override` || anchorMillis == null)
            val record = currentRecordLocked(id) ?: return@synchronized false
            if (record.task.scheduleAnchorOverride == `override` &&
                record.task.scheduleAnchorMillis == anchorMillis) return@synchronized true
            mutateLocked(id) { it.copy(task = it.task.copy(
                scheduleAnchorOverride = `override`, scheduleAnchorMillis = anchorMillis
            )) }
            if (!reschedule(application)) {
                mutateLocked(id) { it.copy(task = it.task.copy(
                    scheduleAnchorOverride = record.task.scheduleAnchorOverride,
                    scheduleAnchorMillis = record.task.scheduleAnchorMillis
                )) }
                return@synchronized false
            }
            true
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
            check(id !in runs && id !in recoveryTasks && id !in previews) { "Sync task is busy" }
            check(!repository.hasRecoveryJournals(id) &&
                currentRecordLocked(id)?.detail != "recovery_required") {
                "Resolve recovery before removing the task"
            }
            repository.remove(id)
            publishLocked()
        }
        SyncNotifications.clearAttention(application, id)
        SyncNotifications.clearPaused(application, id)
        reschedule(application)
    }

    internal fun clearComparisonCache(id: String): Boolean = synchronized(lock) {
        if (id in runs || id in recoveryTasks || id in previews || currentRecordLocked(id) == null) {
            return@synchronized false
        }
        repository.clearDigestCache(id)
    }

    fun pause(id: String) {
        synchronized(lock) {
            if (id in previews) return@synchronized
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

    /** Recovery reads and mutations share the sync executor, including overlapping task roots. */
    suspend fun getRecoveryItems(id: String,
        onItems: (List<SyncRecoveryItem>) -> Unit = {},
        onProgress: (SyncRecoveryProgress) -> Unit = {}): List<SyncRecoveryItem> {
        onProgress(SyncRecoveryProgress(SyncRecoveryStage.WAITING))
        return recoveryWork(id, false) { record, checkCancelled ->
            val progress = recoveryProgressObserver(onProgress, checkCancelled)
            val items = SyncRecoveryEngine.discover(record.task,
                repository.getRecoveryJournals(id), record.baseline,
                recoveryReadCallbacks(checkCancelled), { checkCancelled(); onItems(it) }, progress)
            if (items.isEmpty()) synchronized(lock) {
                if (currentRecordLocked(id)?.detail == "recovery_required") {
                    invalidateRecoveryStateLocked(id, resolved = true)
                }
            }
            items
        }
    }

    suspend fun compareRecovery(id: String, item: SyncRecoveryItem,
        targetRelativePath: String? = null,
        onProgress: (SyncRecoveryProgress) -> Unit = {}): SyncRecoveryComparison {
        onProgress(SyncRecoveryProgress(SyncRecoveryStage.WAITING))
        return recoveryWork(id, false) { record, checkCancelled ->
            val callbacks = recoveryReadCallbacks(checkCancelled)
            val progress = recoveryProgressObserver(onProgress, checkCancelled)
            progress(SyncRecoveryProgress(SyncRecoveryStage.COMPARING, item.side,
                targetRelativePath ?: item.targetRelativePath ?: item.parentRelativePath))
            // Accept only an item freshly rediscovered for this task. An Intent/UI cannot supply a
            // journal or artifact association belonging to a different task or an obsolete root.
            val currentItem = SyncRecoveryEngine.refreshItem(record.task, item,
                repository.getRecoveryJournals(id), record.baseline, callbacks,
                targetRelativePath = targetRelativePath)
            SyncRecoveryEngine.compare(record.task, currentItem, targetRelativePath, callbacks, progress)
        }
    }

    suspend fun applyRecovery(id: String, comparison: SyncRecoveryComparison,
        action: SyncRecoveryAction,
        onProgress: (SyncRecoveryProgress) -> Unit = {},
        onItems: (List<SyncRecoveryItem>) -> Unit = {}): Unit =
        recoveryWork(id, true, onProgress, onItems) { record, checkCancelled ->
        val currentItem = SyncRecoveryEngine.refreshItem(record.task, comparison.item,
            repository.getRecoveryJournals(id), record.baseline,
            recoveryReadCallbacks(checkCancelled), targetRelativePath = comparison.targetRelativePath)
        check(currentItem.copy(candidateTargetPaths = comparison.item.candidateTargetPaths) ==
            comparison.item) { "Recovery item changed" }
        synchronized(lock) {
            // Approvals and cached comparisons must not outlive a manual filesystem decision.
            invalidateRecoveryStateLocked(id, resolved = false, running = true)
        }
        val ensureWorkerActive = checkCancelled
        var lastProgress = 0L
        val callbacks = SyncRecoveryMutationCallbacks(
            cancellationCheck = ensureWorkerActive,
            progressCallback = { status, completed, total, bytes, totalBytes ->
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastProgress >= 250 || completed == total) {
                    lastProgress = now
                    synchronized(lock) {
                        mutateLocked(id) { it.copy(status = SyncStatus.SYNCING, detail = "recovering",
                            completed = completed, total = total, bytes = bytes, totalBytes = totalBytes) }
                    }
                }
            },
            journalCallback = { journal ->
                synchronized(lock) { repository.saveRecoveryJournal(id, journal) }
            },
            finishedCallback = { journalId ->
                synchronized(lock) { repository.removeRecoveryJournal(id, journalId) }
            }
        )
        SyncRecoveryEngine.apply(record.task, comparison, action, callbacks)
    }

    private fun recoveryReadCallbacks(check: () -> Unit) = object : SyncCallbacks {
        override fun checkCancelled() = check()
        override fun onProgress(status: SyncStatus, completed: Int, total: Int,
            bytes: Long, totalBytes: Long) = Unit
        override fun onOperation(operation: SyncOperation) = Unit
        override fun onCheckpoint(baseline: Map<String, SyncEntry>) = Unit
    }

    private fun recoveryProgressObserver(observer: (SyncRecoveryProgress) -> Unit,
        check: () -> Unit): (SyncRecoveryProgress) -> Unit {
        var lastProgress: SyncRecoveryProgress? = null
        var lastMillis = 0L
        return { progress ->
            check()
            val now = android.os.SystemClock.elapsedRealtime()
            if (lastProgress == null || progress.stage != lastProgress?.stage ||
                progress.side != lastProgress?.side || now - lastMillis >= 250 ||
                (progress.totalBytes != null && progress.checkedBytes == progress.totalBytes)) {
                lastProgress = progress
                lastMillis = now
                observer(progress)
            }
        }
    }

    private suspend fun <T> recoveryWork(id: String, mutating: Boolean,
        onProgress: (SyncRecoveryProgress) -> Unit = {},
        onFinalItems: ((List<SyncRecoveryItem>) -> Unit)? = null,
        work: (SyncRecord, () -> Unit) -> T): T = suspendCancellableCoroutine { continuation ->
        synchronized(lock) {
            try {
                check(initialized && !StartupRecovery.shouldRecover) { "Sync is unavailable" }
                if (id in runs || id in recoveryTasks || id in previews) throw SyncRecoveryBusyException(id)
                val record = currentRecordLocked(id) ?: throw IOException("Sync task is unavailable")
                val owner = Any()
                recoveryTasks += id
                recoveryTaskOwners[id] = owner
                publishBusyTaskIdsLocked()
                fun releaseReservation() {
                    if (recoveryTaskOwners[id] === owner) {
                        recoveryTaskOwners.remove(id)
                        recoveryTasks -= id
                        publishBusyTaskIdsLocked()
                    }
                }
                val token = UUID.randomUUID().toString()
                val stopSignal = SyncRecoveryStopSignal()
                lateinit var request: RecoveryRequest
                val failBeforeStart: (Throwable) -> Unit = { exception ->
                    if (continuation.isActive) continuation.resumeWithException(exception)
                }
                val enqueue = {
                    try {
                        executor.execute {
                            var result: T? = null
                            var failure: Throwable? = null
                            var workBegan = false
                            val shouldStart = synchronized(lock) {
                                if (recoveryRequests[token] !== request || request.stopSignal.isStopped ||
                                    !continuation.isActive) false
                                else {
                                    request.workerStarted = true
                                    request.workerThread = Thread.currentThread()
                                    true
                                }
                            }
                            if (!shouldStart) return@execute
                            try {
                                workBegan = true
                                val checkCancelled = {
                                    request.stopSignal.check()
                                    if (!mutating && !continuation.isActive) throw InterruptedIOException()
                                }
                                val limiter = SyncBandwidthLimiter({ bandwidthLimitMbps }, checkCancelled)
                                result = NetworkTransferContext.withControl(limiter) {
                                    work(record, checkCancelled)
                                }
                            } catch (exception: Throwable) {
                                failure = exception
                            } finally {
                                var resolved = false
                                val serviceStopped = request.stopSignal.isStopped
                                if (mutating && workBegan && !serviceStopped) try {
                                    val current = synchronized(lock) { currentRecordLocked(id) }
                                    if (current != null) {
                                        // Keep the service lease through the final inventory read and state update.
                                        resolved = SyncRecoveryEngine.discover(current.task,
                                            repository.getRecoveryJournals(id), current.baseline,
                                            recoveryReadCallbacks {
                                                request.stopSignal.check()
                                            }, onProgress = onProgress).also { onFinalItems?.invoke(it) }.isEmpty()
                                    }
                                } catch (exception: Exception) {
                                    if (failure == null) failure = exception
                                }
                                val serviceFinished = synchronized(lock) {
                                    try {
                                        if (mutating && workBegan) invalidateRecoveryStateLocked(
                                            id, resolved = resolved && !request.stopSignal.isStopped)
                                    } catch (exception: Exception) {
                                        if (failure == null) failure = exception
                                    } finally {
                                        request.workerThread = null
                                        recoveryRequests.remove(token, request)
                                        releaseReservation()
                                    }
                                    request.onServiceFinished.also { request.onServiceFinished = null }
                                }
                                Thread.interrupted()
                                serviceFinished?.invoke()
                            }
                            if (continuation.isActive) {
                                val error = failure
                                if (error != null) continuation.resumeWithException(error)
                                else {
                                    @Suppress("UNCHECKED_CAST")
                                    continuation.resume(result as T)
                                }
                            }
                        }
                    } catch (exception: Exception) {
                        failRecoveryRequest(token, exception)
                    }
                    Unit
                }
                request = RecoveryRequest(token, id, owner, mutating, enqueue, failBeforeStart,
                    ::releaseReservation, stopSignal)
                recoveryRequests[token] = request
                continuation.invokeOnCancellation {
                    val serviceFinished = synchronized(lock) {
                        if (recoveryRequests[token] !== request) null
                        else if (!request.workerStarted) {
                            request.stopSignal.stop()
                            recoveryRequests.remove(token)
                            releaseReservation()
                            request.onServiceFinished.also { request.onServiceFinished = null }
                        } else {
                            if (!mutating) request.workerThread?.interrupt()
                            null
                        }
                    }
                    serviceFinished?.invoke()
                }
                try {
                    ContextCompat.startForegroundService(application, Intent(application,
                        SyncForegroundService::class.java).setAction(SyncForegroundService.ACTION_RECOVERY)
                        .putExtra(SyncForegroundService.EXTRA_RECOVERY_TOKEN, token))
                } catch (exception: Exception) {
                    stopSignal.stop()
                    recoveryRequests.remove(token)
                    releaseReservation()
                    throw exception
                }
            } catch (exception: Exception) {
                continuation.resumeWithException(exception)
            }
        }
    }

    internal fun recoveryRequestTaskId(token: String): String? = synchronized(lock) {
        recoveryRequests[token]?.id
    }

    internal fun acceptRecoveryRequest(token: String, onFinished: () -> Unit): Boolean {
        val request = synchronized(lock) {
            val current = recoveryRequests[token] ?: return false
            if (current.accepted || current.stopSignal.isStopped) return false
            current.accepted = true
            current.onServiceFinished = onFinished
            current
        }
        request.enqueue()
        return true
    }

    internal fun failRecoveryRequest(token: String, failure: Throwable): Boolean {
        val (request, serviceFinished) = synchronized(lock) {
            val current = recoveryRequests[token] ?: return false
            if (current.workerStarted) return false
            current.stopSignal.stop()
            recoveryRequests.remove(token)
            current.releaseReservation()
            val callback = current.onServiceFinished
            current.onServiceFinished = null
            current to callback
        }
        request.failBeforeStart(failure)
        serviceFinished?.invoke()
        return true
    }

    internal fun stopRecoveryRequest(token: String) {
        val request = synchronized(lock) {
            val current = recoveryRequests[token] ?: return
            current.stopSignal.stop()
            if (current.workerStarted) current.workerThread?.interrupt()
            current
        }
        if (!request.workerStarted) failRecoveryRequest(token, InterruptedIOException())
    }

    private fun invalidateRecoveryStateLocked(id: String, resolved: Boolean, running: Boolean = false) {
        repository.clearDigestCache(id)
        repository.clearComparison(id)
        mutateLocked(id) { it.copy(status = if (running) SyncStatus.SYNCING else SyncStatus.PAUSED,
            detail = if (running) "recovering" else if (resolved) "recovery_resolved" else "recovery_required",
            pendingDeletes = emptyList(), pendingPlanFingerprint = null, pendingResolution = null,
            conflicts = emptyList(), scanProgress = null, estimatedRemainingMillis = null,
            rememberedChoices = emptyMap()) }
        SyncNotifications.clearAttention(application, id)
        SyncNotifications.clearPaused(application, id)
    }

    private fun restoreRecoveryStateLocked() {
        repository.list().filter { repository.hasRecoveryJournals(it.task.id) }.forEach {
            repository.update(it.copy(status = SyncStatus.PAUSED, detail = "recovery_required",
                estimatedRemainingMillis = null, rememberedChoices = emptyMap()))
        }
    }
    /** Returns the captured snapshots for a paused conflict, loading them only when requested. */
    fun comparison(id: String): SyncComparison? = synchronized(lock) { repository.comparison(id) }

    internal fun dismissConflictNotification(id: String, comparisonFingerprint: String) = synchronized(lock) {
        val record = repository.get(id) ?: return@synchronized
        if (record.status != SyncStatus.CONFLICT ||
            (record.pendingResolution?.comparisonFingerprint ?: record.pendingPlanFingerprint) !=
                comparisonFingerprint) return@synchronized
        // Keep late terminal notifications dismissed even after the review screen closes.
        runs[id]?.reviewedConflictFingerprint = comparisonFingerprint
        SyncNotifications.clearAttention(application, id)
    }

    /** Builds a no-write preview against the persisted comparison. A missing or stale comparison returns null. */
    fun prepareResolution(id: String, resolution: SyncResolution): SyncPlan? = synchronized(lock) {
        val record = repository.get(id) ?: return@synchronized null
        if (record.status != SyncStatus.CONFLICT) return@synchronized null
        val comparison = repository.comparison(id) ?: return@synchronized null
        if (resolution.comparisonFingerprint != comparison.originalPlanFingerprint) return@synchronized null
        SyncPlanner.resolve(record.task.mode, comparison.left, comparison.right, comparison.baseline,
            resolution, comparison.identity)
    }

    /** Returns only still-matching per-root drafts for the current persisted conflict. */
    internal fun restoredResolution(id: String, comparison: SyncComparison): SyncResolution? =
        synchronized(lock) {
            val record = repository.get(id) ?: return@synchronized null
            if (record.status != SyncStatus.CONFLICT || record.detail == "recovery_required" ||
                repository.hasRecoveryJournals(id)
            ) return@synchronized null
            val currentComparison = repository.comparison(id) ?: return@synchronized null
            if (currentComparison != comparison) return@synchronized null
            val choices = SyncResolutionMemory.restore(record.task.mode, currentComparison,
                record.rememberedChoices)
            if (choices.isEmpty()) return@synchronized null
            SyncResolution(currentComparison.originalPlanFingerprint, choices)
        }

    /** Atomically records a one-time resolution approval only while the reviewed conflict is current. */
    fun approveResolution(id: String, resolution: SyncResolution, planFingerprint: String): Boolean =
        synchronized(lock) {
            if (id in runs || id in recoveryTasks || id in previews) return@synchronized false
            val record = repository.get(id) ?: return@synchronized false
            if (record.status != SyncStatus.CONFLICT) return@synchronized false
            val comparison = repository.comparison(id) ?: return@synchronized false
            if (resolution.comparisonFingerprint != comparison.originalPlanFingerprint) return@synchronized false
            val preview = SyncPlanner.resolve(record.task.mode, comparison.left, comparison.right,
                comparison.baseline, resolution, comparison.identity)
            if (preview.fingerprint != planFingerprint) return@synchronized false
            mutateLocked(id) { it.copy(pendingResolution = resolution,
                pendingPlanFingerprint = preview.fingerprint,
                rememberedChoices = SyncResolutionMemory.capture(it.task.mode, comparison, resolution)) }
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

    fun setScheduleAnchorMillis(value: Long?): Boolean = synchronized(lock) {
        require(SyncSchedulePolicy.isValidAnchor(value))
        val previous = repository.scheduleAnchorMillis
        if (previous == value) return@synchronized true
        repository.scheduleAnchorMillis = value
        publishSettingsLocked()
        if (!reschedule(application)) {
            repository.scheduleAnchorMillis = previous
            publishSettingsLocked()
            return@synchronized false
        }
        true
    }

    fun reschedule(context: Context): Boolean = synchronized(lock) {
        // Canceling the platform job would also stop the scheduled runs it currently owns.
        // A newly manual-only task finishes its accepted run before the shared job is removed.
        val hasAcceptedScheduledRun = runs.values.any { run ->
            !run.manual && currentTaskLocked(run.id)?.let {
                it.enabled && it.isBackgroundEnabled(repository.backgroundEnabled)
            } == true
        }
        val shouldSchedule = notificationsAllowed(context) && (hasAcceptedScheduledRun ||
            repository.list().any { it.task.isSchedulingEnabled(repository.backgroundEnabled) })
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

    /** Scans both roots and builds the current plan without changing files or sync history. */
    internal fun preview(id: String, callbacks: SyncCallbacks): SyncRunResult {
        val record = synchronized(lock) {
            if (id in runs || id in recoveryTasks || id in previews) throw SyncRecoveryBusyException(id)
            val current = repository.get(id) ?: throw IOException("Sync task no longer exists")
            if (repository.hasRecoveryJournals(id) || current.detail == "recovery_required") {
                throw IOException("Sync recovery is required before previewing this task")
            }
            if (SyncNetworkPolicy.blocked(application, current.task, repository.blockMobileTwoWay)) {
                throw IOException("Sync preview is waiting for a non-mobile connection")
            }
            previews += id
            publishBusyTaskIdsLocked()
            current
        }
        try {
            val networkCheck = SyncCancellationCheck(
                isImmediatelyCancelled = { Thread.currentThread().isInterrupted },
                checkPolicy = {
                    if (SyncNetworkPolicy.blocked(application, record.task, settings.value.blockMobileTwoWay)) {
                        throw InterruptedIOException("Sync preview is waiting for a non-mobile connection")
                    }
                }
            )
            val guardedCallbacks = object : SyncCallbacks by callbacks {
                override fun checkCancelled() {
                    callbacks.checkCancelled()
                    networkCheck.check()
                }
            }
            guardedCallbacks.checkCancelled()
            val digestCaches = repository.loadDigestCaches(id) {
                Thread.currentThread().isInterrupted
            }
            val control = SyncBandwidthLimiter({ bandwidthLimitMbps }, guardedCallbacks::checkCancelled)
            return NetworkTransferContext.withControl(control) {
                SyncRunner.run(
                    Paths.get(URI(record.task.leftUri)), Paths.get(URI(record.task.rightUri)),
                    record.task.mode, record.baseline, null, guardedCallbacks, digestCaches,
                    previewOnly = true
                )
            }
        } finally {
            synchronized(lock) {
                previews -= id
                publishBusyTaskIdsLocked()
            }
        }
    }

    internal fun runManual(id: String, approval: String?, onFinished: () -> Unit): Boolean =
        enqueue(id, true, approval, onFinished)

    internal fun resumeFromNotification(id: String, onFinished: () -> Unit): Boolean =
        enqueue(id, true, null, onFinished, requireNotificationResume = true)

    internal fun runScheduled(onFinished: () -> Unit): List<String> {
        if (!notificationsAllowed(application)) return emptyList()
        val due = synchronized(lock) {
            SyncSchedulePolicy.dueTasks(repository.list(), System.currentTimeMillis(),
                repository.backgroundEnabled, repository.scheduleAnchorMillis)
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
            if (id in runs || id in recoveryTasks || id in previews) return false
            val record = repository.get(id) ?: return false
            if (repository.hasRecoveryJournals(id) || record.detail == "recovery_required") {
                mutateLocked(id) { it.copy(status = SyncStatus.PAUSED, detail = "recovery_required",
                    estimatedRemainingMillis = null) }
                return false
            }
            if (requireNotificationResume && !SyncNotifications.isNotificationResumable(record)) return false
            if (!manual && (!record.task.isSchedulingEnabled(repository.backgroundEnabled) ||
                    record.status !in setOf(SyncStatus.IDLE, SyncStatus.COMPLETE, SyncStatus.ERROR))) return false
            if (!manual && !SyncSchedulePolicy.isDue(record, System.currentTimeMillis(),
                    repository.backgroundEnabled, repository.scheduleAnchorMillis)) return false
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
            publishBusyTaskIdsLocked()
            if (resolution?.mirrorSide != null) repository.clearDigestCache(id)
            SyncNotifications.clearAttention(application, id)
            SyncNotifications.clearPaused(application, id)
            mutateLocked(id) { it.copy(status = SyncStatus.SCANNING, completed = 0, total = 0,
                bytes = 0, totalBytes = 0, detail = if (resolution != null) "checking_resolution" else "",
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
        val completedJournals = mutableSetOf<String>()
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
                        completedJournals.forEach { repository.removeRecoveryJournal(run.id, it) }
                        completedJournals.clear()
                    }
                }
            }
            override fun onRecoveryJournal(journal: SyncRecoveryJournal) {
                synchronized(lock) { repository.saveRecoveryJournal(run.id, journal) }
            }
            override fun onRecoveryFinished(journalId: String) {
                completedJournals += journalId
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
            // Legacy artifacts have no journal yet. Preserve their protection even if writing
            // the checkpoint fails before durable journals can be retired.
            recoveryRequired = result.detail == "recovery_required"
            callbacks.onCheckpoint(result.baseline)
            recoveryRequired = recoveryRequired || repository.hasRecoveryJournals(run.id)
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
                mutateLocked(run.id) { it.copy(status = if (recoveryRequired) SyncStatus.PAUSED
                    else if (networkDeferred) SyncStatus.IDLE else result.status,
                    detail = if (recoveryRequired) "recovery_required"
                    else if (networkDeferred) "mobile_data" else result.detail,
                    estimatedRemainingMillis = null,
                    lastRunMillis = if (networkDeferred) 0 else it.lastRunMillis,
                    initialized = result.status == SyncStatus.COMPLETE || it.initialized,
                    pendingDeletes = if (result.status == SyncStatus.DELETION_REVIEW)
                        result.plan.operations.filter { op -> op.kind == SyncOperationKind.DELETE }
                            .map { op -> "${op.side.name}: ${op.relativePath}" } else emptyList(),
                    pendingPlanFingerprint = if (result.status == SyncStatus.DELETION_REVIEW ||
                        result.status == SyncStatus.CONFLICT) result.plan.fingerprint else null,
                    conflicts = result.plan.conflicts, pendingResolution = null,
                    rememberedChoices = when {
                        recoveryRequired -> emptyMap()
                        !networkDeferred && result.status == SyncStatus.CONFLICT && result.comparison != null ->
                            SyncResolutionMemory.prune(it.task.mode, result.comparison, it.rememberedChoices)
                        !networkDeferred && result.status == SyncStatus.COMPLETE -> emptyMap()
                        else -> it.rememberedChoices
                    }) }
            }
            notifyRunAttention(run)
        } catch (_: InterruptedIOException) {
            synchronized(lock) {
                recoveryRequired = recoveryRequired || repository.hasRecoveryJournals(run.id)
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
                    lastRunMillis = if (networkDeferred) 0 else it.lastRunMillis,
                    rememberedChoices = if (recoveryRequired) emptyMap() else it.rememberedChoices) }
            }
            if (recoveryRequired) notifyRunAttention(run)
        } catch (exception: Exception) {
            synchronized(lock) {
                recoveryRequired = recoveryRequired || repository.hasRecoveryJournals(run.id)
                run.terminalEvent = if (recoveryRequired) "RECOVERY_REQUIRED" else if (run.cancelled.get())
                    "INTERRUPTED" else "ERROR"
                run.terminalReason = run.stopReason ?: if (recoveryRequired) "recovery_required" else
                    if (run.cancelled.get()) "interrupted" else "error"
                run.failure = SyncFailureDiagnostic.from(exception, run.currentStage,
                    run.currentSide, run.currentPath)
                if (!recoveryRequired && !run.cancelled.get() &&
                    run.failure?.taskErrorDetail == "ambiguous_unicode_name") {
                    run.terminalReason = "ambiguous_unicode_name"
                }
                mutateLocked(run.id) { it.copy(status = if (recoveryRequired) SyncStatus.PAUSED else if (run.cancelled.get()) {
                    if (run.retryAllowed && it.task.enabled) SyncStatus.IDLE else SyncStatus.PAUSED
                } else SyncStatus.ERROR,
                    estimatedRemainingMillis = null,
                    detail = if (recoveryRequired) "recovery_required"
                        else run.failure?.taskErrorDetail ?: "io_error",
                    rememberedChoices = if (recoveryRequired) emptyMap() else it.rememberedChoices) }
            }
            notifyRunAttention(run)
        } finally {
            networkWatch?.let { runCatching { it.close() } }
            SyncNotifications.clearProgress(application, run.id)
            synchronized(lock) {
                run.runnerThread = null
                runs.remove(run.id)
                publishBusyTaskIdsLocked()
                finishRunLogLocked(run)
                notifyRunAttention(run, allowResume = true)
                // Serialize retirement with callbacks: an old watch must not interrupt the next run.
                Thread.interrupted()
            }
            runCatching { reschedule(application) }
            handler.post(onFinished)
        }
    }

    private fun notifyRunAttention(run: Run, allowResume: Boolean = false) = synchronized(lock) {
        val record = repository.get(run.id) ?: return@synchronized
        val comparisonFingerprint = record.pendingResolution?.comparisonFingerprint ?: record.pendingPlanFingerprint
        if (record.status == SyncStatus.CONFLICT && run.reviewedConflictFingerprint != null &&
            run.reviewedConflictFingerprint == comparisonFingerprint) {
            SyncNotifications.clearAttention(application, run.id)
        } else {
            SyncNotifications.attention(application, record, allowResume)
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
    private fun publishBusyTaskIdsLocked() {
        mutableBusyTaskIds.value = (runs.keys + recoveryTasks + previews).toSet()
    }
    private fun publishLocked() { mutableRecords.value = repository.list() }
    private fun publishSettingsLocked() {
        cachedBandwidthLimitMbps = repository.bandwidthLimitMbps
        mutableSettings.value = SyncSettings(repository.backgroundEnabled, repository.blockMobileTwoWay,
            repository.scheduleAnchorMillis)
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
        // Read and written only while holding the manager lock.
        var reviewedConflictFingerprint: String? = null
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
