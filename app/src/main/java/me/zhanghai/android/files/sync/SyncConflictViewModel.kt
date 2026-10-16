/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class SyncInspectionKey(val side: SyncSide, val path: String)
internal data class SyncInspectionState(
    val bytesRead: Long = 0,
    val result: SyncMediaInspectionResult? = null
)

internal class SyncConflictViewModel : ViewModel() {
    private val mutableRevision = MutableStateFlow(0)
    val revision = mutableRevision.asStateFlow()
    var presentation: SyncComparisonPresentation? = null
        private set
    var selection: SyncResolutionSelection? = null
        private set
    var task: SyncTask? = null
        private set
    var loading = false
        private set
    var failed = false
        private set
    var busy = false
    var pendingStartFingerprint: String? = null
    var pendingRefresh = false
    val expandedFolders = mutableSetOf<String>()
    val inspections = mutableMapOf<SyncInspectionKey, SyncInspectionState>()
    var activeInspection: SyncInspectionKey? = null
        private set
    private var inspectionJob: Job? = null
    private var inspectionGeneration = 0
    private var loaded = false

    fun load(id: String, reload: Boolean = false) {
        if (loading || (loaded && !reload)) return
        cancelInspection()
        inspections.clear()
        loading = true
        changed()
        viewModelScope.launch {
            try {
                val loadedState = withContext(Dispatchers.IO) {
                    val comparison = SyncManager.comparison(id) ?: return@withContext null
                    val record = SyncManager.records.value.firstOrNull { it.task.id == id }
                    val pending = record?.pendingResolution
                    val pendingPreview = pending?.let {
                        runCatching { SyncManager.prepareResolution(id, it) }.getOrNull()
                    }
                    val initial = pending?.takeIf {
                        pendingPreview?.fingerprint != null &&
                            pendingPreview.fingerprint == record?.pendingPlanFingerprint
                    } ?: SyncManager.restoredResolution(id, comparison)
                    SyncComparisonPresentation(comparison) to initial
                }
                val record = SyncManager.records.value.firstOrNull { it.task.id == id }
                task = record?.task
                presentation = loadedState?.first
                selection = loadedState?.let { (loadedPresentation, initial) ->
                    SyncResolutionSelection(loadedPresentation.comparison, initial)
                }
                expandedFolders.clear()
                failed = false
                loaded = true
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                failed = true
            } finally {
                loading = false
                changed()
            }
        }
    }

    fun changed() { mutableRevision.value++ }

    fun inspect(id: String, context: Context, side: SyncSide, path: String) {
        val key = SyncInspectionKey(side, path)
        if (activeInspection == key) { cancelInspection(); return }
        if (activeInspection != null || busy || !isCurrent(id)) return
        val currentPresentation = presentation ?: return
        val entry = currentPresentation.snapshot(side)[path]?.takeUnless { it.directory } ?: return
        val currentTask = SyncManager.records.value.firstOrNull { it.task.id == id }?.task ?: return
        val root = if (side == SyncSide.LEFT) currentTask.leftUri else currentTask.rightUri
        val generation = ++inspectionGeneration
        activeInspection = key
        inspections[key] = SyncInspectionState()
        changed()
        inspectionJob = viewModelScope.launch {
            try {
                var lastProgressTime = 0L
                val result = SyncMediaInspector.inspect(context.applicationContext, root, path, entry) { bytes ->
                    val now = SystemClock.uptimeMillis()
                    if (now - lastProgressTime >= 150 || bytes == entry.size) {
                        lastProgressTime = now
                        viewModelScope.launch {
                            if (inspectionGeneration == generation && activeInspection == key) {
                                inspections[key] = SyncInspectionState(bytes)
                                changed()
                            }
                        }
                    }
                }
                if (generation == inspectionGeneration) {
                    inspections[key] = SyncInspectionState(entry.size, result)
                }
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                if (generation == inspectionGeneration) {
                    inspections[key] = SyncInspectionState(result = SyncMediaInspectionResult(SyncMediaInspectionStatus.UNREADABLE))
                }
            } finally {
                if (generation == inspectionGeneration) {
                    activeInspection = null
                    inspectionJob = null
                    changed()
                }
            }
        }
    }

    fun cancelInspection() {
        inspectionGeneration++
        inspectionJob?.cancel()
        inspectionJob = null
        activeInspection?.let { inspections.remove(it) }
        activeInspection = null
        changed()
    }

    fun isCurrent(id: String): Boolean {
        val comparison = presentation?.comparison ?: return false
        val current = SyncManager.records.value.firstOrNull { it.task.id == id } ?: return false
        return current.status == SyncStatus.CONFLICT &&
            (current.pendingResolution?.comparisonFingerprint ?: current.pendingPlanFingerprint) ==
                comparison.originalPlanFingerprint
    }
}
