/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal data class SyncRecoveryRowState(
    val item: SyncRecoveryItem,
    val targetRelativePath: String? = item.targetRelativePath,
    val legacyTargetRequest: String? = item.targetRelativePath,
    val comparison: SyncRecoveryComparison? = null,
    val compareFailed: Boolean = false
)

internal data class SyncRecoveryUiState(
    val loading: Boolean = false,
    val waitingForRecovery: Boolean = false,
    val busyItemId: String? = null,
    val rows: List<SyncRecoveryRowState> = emptyList(),
    val failed: Boolean = false,
    val cancelled: Boolean = false,
    val comparing: Boolean = false,
    val inventoryComplete: Boolean = false,
    val progress: SyncRecoveryProgress? = null,
    val failure: Throwable? = null,
    val notice: SyncRecoveryNotice? = null,
    val noticeFailure: Throwable? = null
)

internal enum class SyncRecoveryNotice { APPLIED, FAILED }

internal class SyncRecoveryViewModel : ViewModel() {
    private val mutableState = MutableStateFlow(SyncRecoveryUiState())
    val state = mutableState.asStateFlow()
    private var loaded = false
    private var readJob: Job? = null
    private var readJobGeneration = 0L
    private val readGeneration = AtomicLong()

    fun load(
        taskId: String,
        force: Boolean = false,
        noticeOnComplete: SyncRecoveryNotice? = null,
        noticeFailureOnComplete: Throwable? = null
    ) {
        val old = mutableState.value
        if ((old.loading && !old.waitingForRecovery) || old.busyItemId != null || (loaded && !force)) return
        val generation = readGeneration.incrementAndGet()
        val previousRows = old.rows
        loaded = false
        mutableState.value = old.copy(
            loading = true,
            waitingForRecovery = false,
            rows = emptyList(),
            failed = false,
            cancelled = false,
            comparing = false,
            inventoryComplete = false,
            progress = SyncRecoveryProgress(SyncRecoveryStage.DISCOVERING),
            failure = null,
            notice = null,
            noticeFailure = noticeFailureOnComplete
        )
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val pendingItems = AtomicReference<List<SyncRecoveryItem>?>(null)
            val lastInventoryUpdate = AtomicLong(0L)
            fun publishDiscovered(items: List<SyncRecoveryItem>) {
                pendingItems.set(items)
                val now = SystemClock.elapsedRealtime()
                if (mutableState.value.rows.isEmpty() || now - lastInventoryUpdate.get() >= 125L) {
                    pendingItems.getAndSet(null)?.let { mergeDiscovered(generation, it, previousRows) }
                    lastInventoryUpdate.set(now)
                }
            }
            try {
                val items = withContext(Dispatchers.IO) {
                    SyncManager.getRecoveryItems(
                        taskId,
                        onItems = ::publishDiscovered,
                        onProgress = { updateProgress(generation, it) }
                    )
                }
                pendingItems.set(null)
                val rows = buildRows(items, previousRows)
                mutableState.update { current ->
                    if (readGeneration.get() != generation) current else SyncRecoveryUiState(
                        rows = rows,
                        inventoryComplete = true,
                        notice = noticeOnComplete,
                        noticeFailure = noticeFailureOnComplete
                    )
                }
                if (readGeneration.get() == generation) loaded = true
            } catch (exception: SyncRecoveryBusyException) {
                pendingItems.getAndSet(null)?.let { mergeDiscovered(generation, it, previousRows) }
                mutableState.update { current ->
                    if (readGeneration.get() != generation) current else current.copy(
                        loading = true,
                        waitingForRecovery = true,
                        rows = previousRows.map { it.copy(comparison = null, compareFailed = false) },
                        failed = false,
                        cancelled = false,
                        comparing = false,
                        inventoryComplete = false,
                        progress = SyncRecoveryProgress(SyncRecoveryStage.WAITING),
                        failure = null,
                        notice = null,
                        noticeFailure = noticeFailureOnComplete
                    )
                }
            } catch (exception: CancellationException) {
                pendingItems.getAndSet(null)?.let { mergeDiscovered(generation, it, previousRows) }
                mutableState.update {
                    if (readGeneration.get() != generation) it else it.copy(
                            loading = false,
                            waitingForRecovery = false,
                            cancelled = true,
                            inventoryComplete = false,
                            notice = noticeOnComplete,
                            noticeFailure = noticeFailureOnComplete
                        )
                }
                throw exception
            } catch (exception: Exception) {
                pendingItems.getAndSet(null)?.let { mergeDiscovered(generation, it, previousRows) }
                mutableState.update {
                    if (readGeneration.get() != generation) it else it.copy(
                            loading = false,
                            waitingForRecovery = false,
                            failed = true,
                            inventoryComplete = false,
                            failure = exception,
                            notice = noticeOnComplete,
                            noticeFailure = noticeFailureOnComplete
                        )
                }
            } finally {
                if (readGeneration.get() == generation && readJobGeneration == generation) {
                    readJob = null
                    readJobGeneration = 0L
                }
            }
        }
        readJob = job
        readJobGeneration = generation
        job.start()
    }

    fun cancelRead() {
        if (mutableState.value.busyItemId == null) readJob?.cancel()
    }

    /** Hashing and comparison are deliberately explicit. Inventory loading never calls this. */
    fun compare(taskId: String, itemId: String) {
        val current = mutableState.value
        if (current.loading || current.busyItemId != null) return
        val row = current.rows.firstOrNull { it.item.id == itemId } ?: return
        compareRow(taskId, row, row.legacyTargetRequest, row.targetRelativePath)
    }

    fun mapTarget(taskId: String, itemId: String, targetPath: String, displayPath: String = targetPath) {
        val current = mutableState.value
        if (current.loading || current.busyItemId != null) return
        val row = current.rows.firstOrNull { it.item.id == itemId } ?: return
        compareRow(taskId, row, targetPath, displayPath)
    }

    private fun compareRow(
        taskId: String,
        row: SyncRecoveryRowState,
        targetPath: String?,
        displayPath: String?
    ) {
        val current = mutableState.value
        val generation = readGeneration.incrementAndGet()
        mutableState.value = current.copy(
            loading = true,
            waitingForRecovery = false,
            failed = false,
            cancelled = false,
            comparing = true,
            progress = SyncRecoveryProgress(
                SyncRecoveryStage.COMPARING,
                side = row.item.side,
                relativePath = targetPath ?: row.item.stageRelativePath ?: row.item.backupRelativePath
            ),
            failure = null,
            notice = null,
            noticeFailure = null,
            rows = current.rows.map {
                if (it.item.id == row.item.id) it.copy(comparison = null, compareFailed = false) else it
            }
        )
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val comparison = withContext(Dispatchers.IO) {
                    SyncManager.compareRecovery(taskId, row.item, targetPath) {
                        updateProgress(generation, it)
                    }
                }
                mutableState.update { latest ->
                    if (readGeneration.get() != generation) latest else latest.copy(
                        loading = false,
                        waitingForRecovery = false,
                        comparing = false,
                        progress = null,
                        failure = null,
                        rows = latest.rows.map {
                            if (it.item.id != row.item.id) it else it.copy(
                                targetRelativePath = comparison.targetRelativePath ?: displayPath,
                                legacyTargetRequest = targetPath,
                                comparison = comparison,
                                compareFailed = false
                            )
                        }
                    )
                }
            } catch (exception: CancellationException) {
                mutableState.update {
                    if (readGeneration.get() != generation) it else it.copy(
                        loading = false, waitingForRecovery = false, cancelled = true, comparing = true
                    )
                }
                throw exception
            } catch (exception: SyncRecoveryBusyException) {
                mutableState.update { latest ->
                    if (readGeneration.get() != generation) latest else latest.copy(
                        loading = true,
                        waitingForRecovery = true,
                        failed = false,
                        cancelled = false,
                        comparing = false,
                        inventoryComplete = false,
                        progress = SyncRecoveryProgress(SyncRecoveryStage.WAITING),
                        failure = null
                    )
                }
            } catch (exception: Exception) {
                mutableState.update { latest ->
                    if (readGeneration.get() != generation) latest else latest.copy(
                        loading = false,
                        waitingForRecovery = false,
                        failed = true,
                        comparing = true,
                        failure = exception,
                        rows = latest.rows.map {
                            if (it.item.id != row.item.id) it else it.copy(
                                targetRelativePath = displayPath,
                                legacyTargetRequest = targetPath,
                                comparison = null,
                                compareFailed = true
                            )
                        }
                    )
                }
            } finally {
                if (readGeneration.get() == generation && readJobGeneration == generation) {
                    readJob = null
                    readJobGeneration = 0L
                }
            }
        }
        readJob = job
        readJobGeneration = generation
        job.start()
    }

    fun apply(taskId: String, itemId: String, action: SyncRecoveryAction) {
        val current = mutableState.value
        if (current.loading || current.busyItemId != null) return
        val row = current.rows.firstOrNull { it.item.id == itemId } ?: return
        val comparison = row.comparison ?: return
        if (action !in comparison.availableActions) return
        mutableState.value = current.copy(
            waitingForRecovery = false,
            busyItemId = itemId, notice = null, noticeFailure = null, failure = null
        )
        viewModelScope.launch {
            var noticeFailure: Throwable? = null
            var waitingForOwner = false
            val finalItems = AtomicReference<List<SyncRecoveryItem>?>(null)
            val notice: SyncRecoveryNotice? = try {
                withContext(Dispatchers.IO) {
                    SyncManager.applyRecovery(taskId, comparison, action,
                        onItems = { finalItems.set(it) })
                }
                SyncRecoveryNotice.APPLIED
            } catch (exception: CancellationException) {
                // The manager deliberately lets a started recovery mutation finish safely.
                throw exception
            } catch (exception: Exception) {
                if (exception is SyncRecoveryBusyException) {
                    waitingForOwner = true
                    null
                } else {
                    noticeFailure = exception
                    SyncRecoveryNotice.FAILED
                }
            }
            if (waitingForOwner) {
                mutableState.update { latest -> latest.copy(
                    loading = true,
                    waitingForRecovery = true,
                    busyItemId = null,
                    rows = latest.rows.map { it.copy(comparison = null, compareFailed = false) },
                    failed = false,
                    cancelled = false,
                    comparing = false,
                    inventoryComplete = false,
                    progress = SyncRecoveryProgress(SyncRecoveryStage.WAITING),
                    failure = null,
                    notice = null,
                    noticeFailure = null
                ) }
                loaded = false
                return@launch
            }
            val items = finalItems.get()
            mutableState.update { latest ->
                val rows = if (items != null) buildRows(items, latest.rows)
                    else latest.rows.map { it.copy(comparison = null, compareFailed = false) }
                latest.copy(
                    loading = false,
                    waitingForRecovery = false,
                    busyItemId = null,
                    rows = rows,
                    failed = items == null && notice == SyncRecoveryNotice.FAILED,
                    cancelled = false,
                    comparing = false,
                    inventoryComplete = items != null,
                    progress = null,
                    failure = if (items == null) noticeFailure else null,
                    notice = notice,
                    noticeFailure = noticeFailure
                )
            }
            loaded = items != null
        }
    }

    private fun updateProgress(generation: Long, progress: SyncRecoveryProgress) {
        mutableState.update { state ->
            if (readGeneration.get() != generation || !state.loading) state
            else state.copy(progress = progress)
        }
    }

    private fun mergeDiscovered(
        generation: Long,
        items: List<SyncRecoveryItem>,
        previousRows: List<SyncRecoveryRowState>
    ) {
        val previous = previousRows.associateBy { it.item.id }
        mutableState.update { current ->
            if (readGeneration.get() != generation || !current.loading) return@update current
            val known = current.rows.associateBy { it.item.id }
            val rows = items.map { item -> rowFromItem(item, known[item.id] ?: previous[item.id]) }
            val found = rows.mapTo(HashSet()) { it.item.id }
            val newlyFound = current.rows.filter { it.item.id !in found }
            current.copy(rows = rows + newlyFound)
        }
    }

    private fun buildRows(
        items: List<SyncRecoveryItem>,
        previousRows: List<SyncRecoveryRowState>
    ): List<SyncRecoveryRowState> {
        val previous = previousRows.associateBy { it.item.id }
        return items.map { item -> rowFromItem(item, previous[item.id]) }
    }

    private fun rowFromItem(item: SyncRecoveryItem, previous: SyncRecoveryRowState?): SyncRecoveryRowState {
        val sameArtifact = previous != null && previous.item.id == item.id &&
            previous.item.side == item.side && previous.item.parentRelativePath == item.parentRelativePath &&
            previous.item.stageRelativePath == item.stageRelativePath &&
            previous.item.backupRelativePath == item.backupRelativePath
        // A chosen legacy name survives a reload only while the same physical artifact is present.
        val target = item.targetRelativePath ?: previous?.takeIf { sameArtifact }?.targetRelativePath
        val request = item.targetRelativePath ?: previous?.takeIf { sameArtifact }?.legacyTargetRequest
        return SyncRecoveryRowState(item, target, request)
    }

    fun consumeNotice() {
        mutableState.value = mutableState.value.copy(notice = null, noticeFailure = null)
    }
}
