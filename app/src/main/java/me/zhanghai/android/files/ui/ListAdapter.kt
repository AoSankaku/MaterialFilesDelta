/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.ui

import androidx.recyclerview.widget.AdapterListUpdateCallback
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job

abstract class ListAdapter<T, VH : RecyclerView.ViewHolder>(
    callback: DiffUtil.ItemCallback<T>,
    private val commitDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
) : RecyclerView.Adapter<VH>() {
    private val listDiffer = ListDiffer(AdapterListUpdateCallback(this), callback)

    val list: List<T>
        get() = listDiffer.list

    override fun getItemCount(): Int = list.size

    fun getItem(position: Int): T = list[position]

    // Disable stable IDs and only let the list callback instruct animation properly.
    final override fun getItemId(position: Int): Long = RecyclerView.NO_ID

    open fun refresh() {
        val list = listDiffer.list
        listDiffer.list = emptyList()
        listDiffer.list = list
    }

    open fun replace(list: List<T>, clear: Boolean) {
        if (clear) {
            listDiffer.list = emptyList()
        }
        listDiffer.list = list
    }

    open fun clear() {
        listDiffer.list = emptyList()
    }

    protected open fun replaceSynchronously(
        list: List<T>,
        clear: Boolean,
        beforeDispatch: (List<T>) -> Unit = {}
    ) {
        listDiffer.replaceSynchronously(list, clear, beforeDispatch)
    }

    protected fun submitList(
        scope: CoroutineScope,
        prepare: suspend () -> List<T>,
        beforeDispatch: (List<T>) -> Unit,
        onCommitted: (List<T>) -> Unit
    ): Job = listDiffer.submitList(
        scope, commitDispatcher, prepare, beforeDispatch, onCommitted
    )
}
