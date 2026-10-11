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
    private var loaded = false

    fun load(id: String, reload: Boolean = false) {
        if (loading || (loaded && !reload)) return
        loading = true
        changed()
        viewModelScope.launch {
            try {
                val loadedPresentation = withContext(Dispatchers.IO) {
                    SyncManager.comparison(id)?.let(::SyncComparisonPresentation)
                }
                val record = SyncManager.records.value.firstOrNull { it.task.id == id }
                task = record?.task
                presentation = loadedPresentation
                selection = loadedPresentation?.let {
                    SyncResolutionSelection(it.comparison, record?.pendingResolution)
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

    fun isCurrent(id: String): Boolean {
        val comparison = presentation?.comparison ?: return false
        val current = SyncManager.records.value.firstOrNull { it.task.id == id } ?: return false
        return current.status == SyncStatus.CONFLICT &&
            (current.pendingResolution?.comparisonFingerprint ?: current.pendingPlanFingerprint) ==
                comparison.originalPlanFingerprint
    }
}
