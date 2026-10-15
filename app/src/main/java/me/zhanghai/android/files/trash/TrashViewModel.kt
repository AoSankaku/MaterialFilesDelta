/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.trash

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.filejob.FileJobService
import me.zhanghai.android.files.ui.ErrorMessages

data class TrashUiState(
    val entries: List<TrashEntry> = emptyList(),
    val selectedIds: Set<String> = emptySet(),
    val loading: Boolean = true,
    val working: Boolean = false,
    val error: String? = null,
    val errorDetails: Throwable? = null
)

class TrashViewModel : ViewModel() {
    private val mutableState = MutableLiveData(TrashUiState())
    val state: LiveData<TrashUiState> = mutableState
    private var refreshJob: Job? = null

    fun refresh() {
        refreshJob?.cancel()
        mutableState.value = current.copy(loading = true, error = null, errorDetails = null)
        refreshJob = viewModelScope.launch {
            try {
                val listing = runInterruptible(Dispatchers.IO) { TrashManager.listWithWarnings() }
                val entries = listing.entries
                val ids = entries.mapTo(mutableSetOf()) { it.id }
                mutableState.value = current.copy(entries = entries,
                    selectedIds = current.selectedIds.intersect(ids), loading = false,
                    error = if (listing.unreadableItems > 0) application.getString(
                        R.string.trash_unreadable_records_format, listing.unreadableItems) else null,
                    errorDetails = null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutableState.value = current.copy(
                    loading = false, error = ErrorMessages.message(application, e), errorDetails = e
                )
            }
        }
    }

    fun toggle(id: String) {
        if (current.working || current.loading) return
        val selected = current.selectedIds.toMutableSet()
        if (!selected.add(id)) selected.remove(id)
        mutableState.value = current.copy(selectedIds = selected)
    }

    fun selectAll() {
        if (current.working || current.loading) return
        val ids = current.entries.mapTo(mutableSetOf()) { it.id }
        mutableState.value = current.copy(selectedIds =
            if (current.selectedIds == ids) emptySet() else ids)
    }

    fun restoreSelected() = perform(current.selectedIds.toList(), false)

    fun delete(ids: List<String>) = perform(ids, true)

    private fun perform(ids: List<String>, delete: Boolean) {
        if (ids.isEmpty() || current.working || current.loading) return
        mutableState.value = current.copy(working = true, error = null, errorDetails = null)
        val completed = {
            mutableState.value = current.copy(working = false)
            refresh()
        }
        try {
            if (delete) FileJobService.deleteTrash(ids, application, completed)
            else FileJobService.restoreTrash(ids, application, completed)
        } catch (e: Exception) {
            mutableState.value = current.copy(
                working = false, error = ErrorMessages.message(application, e), errorDetails = e
            )
        }
    }

    private val current: TrashUiState get() = checkNotNull(mutableState.value)
}
