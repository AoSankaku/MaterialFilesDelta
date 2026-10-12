/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class SyncRecoveryRowState(
    val item: SyncRecoveryItem,
    val targetRelativePath: String? = item.targetRelativePath,
    val legacyTargetRequest: String? = item.targetRelativePath,
    val comparison: SyncRecoveryComparison? = null,
    val compareFailed: Boolean = false
)

internal data class SyncRecoveryUiState(
    val loading: Boolean = false,
    val busyItemId: String? = null,
    val rows: List<SyncRecoveryRowState> = emptyList(),
    val failed: Boolean = false,
    val notice: SyncRecoveryNotice? = null
)

internal enum class SyncRecoveryNotice { APPLIED, FAILED }

internal class SyncRecoveryViewModel : ViewModel() {
    private val mutableState = MutableStateFlow(SyncRecoveryUiState())
    val state = mutableState.asStateFlow()
    private var loaded = false

    fun load(taskId: String, force: Boolean = false) {
        val old = mutableState.value
        if (old.loading || old.busyItemId != null || (loaded && !force)) return
        mutableState.value = old.copy(loading = true, failed = false, notice = null)
        viewModelScope.launch {
            try {
                val items = withContext(Dispatchers.IO) { SyncManager.getRecoveryItems(taskId) }
                val previous = mutableState.value.rows.associateBy { it.item.id }
                val rows = withContext(Dispatchers.IO) {
                    items.map { item ->
                        // A legacy name is retained only after the user explicitly chose it.
                        val target = item.targetRelativePath
                            ?: previous[item.id]?.targetRelativePath
                        val request = item.targetRelativePath
                            ?: previous[item.id]?.legacyTargetRequest
                        // Compare artifacts even when a legacy item has no mapped target yet.
                        // This exposes safe read-only hashes/previews without authorizing mutation.
                        val comparison = runCatching {
                            SyncManager.compareRecovery(taskId, item, request)
                        }.getOrNull()
                        SyncRecoveryRowState(
                            item = item,
                            targetRelativePath = target,
                            legacyTargetRequest = request,
                            comparison = comparison,
                            compareFailed = comparison == null
                        )
                    }
                }
                mutableState.value = SyncRecoveryUiState(rows = rows)
                loaded = true
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                mutableState.value = old.copy(loading = false, failed = true, notice = null)
                loaded = false
            }
        }
    }

    fun mapTarget(taskId: String, itemId: String, targetPath: String, displayPath: String = targetPath) {
        val current = mutableState.value
        if (current.loading || current.busyItemId != null) return
        val row = current.rows.firstOrNull { it.item.id == itemId } ?: return
        mutableState.value = current.copy(loading = true, notice = null)
        viewModelScope.launch {
            val comparison = try {
                withContext(Dispatchers.IO) {
                    SyncManager.compareRecovery(taskId, row.item, targetPath)
                }
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                null
            }
            val latest = mutableState.value
            mutableState.value = latest.copy(
                loading = false,
                rows = latest.rows.map {
                    if (it.item.id != itemId) it else it.copy(
                        targetRelativePath = comparison?.targetRelativePath ?: displayPath,
                        legacyTargetRequest = targetPath,
                        comparison = comparison,
                        compareFailed = comparison == null
                    )
                }
            )
        }
    }

    fun apply(taskId: String, itemId: String, action: SyncRecoveryAction) {
        val current = mutableState.value
        if (current.loading || current.busyItemId != null) return
        val row = current.rows.firstOrNull { it.item.id == itemId } ?: return
        val comparison = row.comparison ?: return
        if (action !in comparison.availableActions) return
        val explicitTargets = current.rows.mapNotNull { previous ->
            previous.targetRelativePath?.takeIf {
                previous.item.targetRelativePath == null
            }?.let { previous.item.id to (it to previous.legacyTargetRequest) }
        }.toMap()
        mutableState.value = current.copy(busyItemId = itemId, notice = null)
        viewModelScope.launch {
            var applied = false
            try {
                withContext(Dispatchers.IO) {
                    SyncManager.applyRecovery(taskId, comparison, action)
                }
                applied = true
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
            }
            // Refresh even after failure: Manager rejects stale comparisons before mutation.
            try {
                val items = withContext(Dispatchers.IO) { SyncManager.getRecoveryItems(taskId) }
                val rows = withContext(Dispatchers.IO) {
                    items.map { item ->
                        val target = item.targetRelativePath ?: explicitTargets[item.id]?.first
                        val request = item.targetRelativePath ?: explicitTargets[item.id]?.second
                        val comparison = runCatching {
                            SyncManager.compareRecovery(taskId, item, request)
                        }.getOrNull()
                        SyncRecoveryRowState(
                            item, target, request, comparison, comparison == null
                        )
                    }
                }
                loaded = true
                mutableState.value = SyncRecoveryUiState(
                    rows = rows,
                    notice = if (applied) SyncRecoveryNotice.APPLIED else SyncRecoveryNotice.FAILED
                )
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                loaded = false
                mutableState.value = SyncRecoveryUiState(
                    rows = current.rows,
                    failed = true,
                    notice = SyncRecoveryNotice.FAILED
                )
            }
        }
    }

    fun consumeNotice() {
        mutableState.value = mutableState.value.copy(notice = null)
    }
}
