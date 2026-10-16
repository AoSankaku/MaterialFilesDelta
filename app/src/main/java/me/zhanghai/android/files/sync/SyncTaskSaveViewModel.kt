/*
 * Copyright (c) 2026 Material Files contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.sync

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class SyncTaskSaveViewModel : ViewModel() {
    private val mutableState = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = mutableState

    fun save(
        name: String,
        left: Path,
        right: Path,
        mode: SyncMode,
        intervalMinutes: Int,
        logEnabled: Boolean,
        scheduleAnchorOverride: Boolean = false,
        scheduleAnchorMillis: Long? = null
    ) {
        if (mutableState.value == State.Saving) return
        mutableState.value = State.Saving
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    SyncManager.addTask(
                        name, left, right, mode, intervalMinutes, logEnabled,
                        scheduleAnchorOverride, scheduleAnchorMillis
                    )
                    State.Saved
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    State.Error
                }
            }
            mutableState.value = result
        }
    }

    fun consumeResult() {
        if (mutableState.value != State.Saving) mutableState.value = State.Idle
    }

    enum class State { Idle, Saving, Saved, Error }
}
