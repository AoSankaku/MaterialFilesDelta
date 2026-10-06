/*
 * Copyright (c) 2020 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.ui

import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListUpdateCallback
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ListDiffer<T>(
    private val updateCallback: ListUpdateCallback,
    private val diffCallback: DiffUtil.ItemCallback<T>
) {
    private var _list: List<T> = emptyList()
    private var generation = 0L
    private var submissionJob: Job? = null

    var list: List<T>
        get() = _list
        set(newList) {
            invalidateSubmissions()
            commitList(newList) {}
        }

    fun replaceSynchronously(
        newList: List<T>,
        clear: Boolean,
        beforeDispatch: (List<T>) -> Unit
    ) {
        invalidateSubmissions()
        if (clear) commitList(emptyList(), beforeDispatch)
        commitList(newList, beforeDispatch)
    }

    fun submitList(
        scope: CoroutineScope,
        commitDispatcher: CoroutineDispatcher,
        prepare: suspend () -> List<T>,
        beforeDispatch: (List<T>) -> Unit,
        onCommitted: (List<T>) -> Unit
    ): Job {
        val currentGeneration = invalidateSubmissions()
        val oldList = _list
        val job = scope.launch {
            val (newList, result) = withContext(Dispatchers.Default) {
                val workerContext = currentCoroutineContext()
                val preparedList = prepare()
                workerContext.ensureActive()
                preparedList to calculateDiff(oldList, preparedList) {
                    workerContext.ensureActive()
                }
            }
            withContext(commitDispatcher) {
                if (currentGeneration != generation) return@withContext
                beforeDispatch(newList)
                _list = newList
                result.dispatchUpdatesTo(updateCallback)
                if (currentGeneration == generation) onCommitted(newList)
            }
        }
        if (currentGeneration == generation) submissionJob = job
        return job
    }

    private fun commitList(newList: List<T>, beforeDispatch: (List<T>) -> Unit) {
        if (newList === _list || newList.isEmpty() && _list.isEmpty()) return
        if (newList.isEmpty()) {
            val oldListSize = _list.size
            beforeDispatch(newList)
            _list = emptyList()
            updateCallback.onRemoved(0, oldListSize)
            return
        }
        if (_list.isEmpty()) {
            beforeDispatch(newList)
            _list = newList
            updateCallback.onInserted(0, newList.size)
            return
        }
        val result = calculateDiff(_list, newList)
        beforeDispatch(newList)
        _list = newList
        result.dispatchUpdatesTo(updateCallback)
    }

    private fun calculateDiff(
        oldList: List<T>,
        newList: List<T>,
        ensureActive: () -> Unit = {}
    ): DiffUtil.DiffResult =
        DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int {
                ensureActive()
                return oldList.size
            }

            override fun getNewListSize(): Int {
                ensureActive()
                return newList.size
            }

            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                ensureActive()
                val oldItem: T? = oldList[oldItemPosition]
                val newItem: T? = newList[newItemPosition]
                return if (oldItem != null && newItem != null) {
                    diffCallback.areItemsTheSame(oldItem, newItem)
                } else {
                    oldItem == null && newItem == null
                }
            }

            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                ensureActive()
                val oldItem: T? = oldList[oldItemPosition]
                val newItem: T? = newList[newItemPosition]
                return if (oldItem != null && newItem != null) {
                    diffCallback.areContentsTheSame(oldItem, newItem)
                } else if (oldItem == null && newItem == null) {
                    true
                } else {
                    throw AssertionError()
                }
            }

            override fun getChangePayload(oldItemPosition: Int, newItemPosition: Int): Any? {
                val oldItem: T? = oldList[oldItemPosition]
                val newItem: T? = newList[newItemPosition]
                return if (oldItem != null && newItem != null) {
                    diffCallback.getChangePayload(oldItem, newItem)
                } else {
                    throw AssertionError()
                }
            }
        })

    private fun invalidateSubmissions(): Long {
        submissionJob?.cancel()
        submissionJob = null
        return ++generation
    }
}
