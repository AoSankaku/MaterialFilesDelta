/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filejob

import android.os.Handler
import android.os.Looper
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData

internal data class FileJobProgressSnapshot(
    val id: Int,
    val title: CharSequence,
    val text: CharSequence?,
    val max: Int,
    val progress: Int,
    val indeterminate: Boolean
)

internal object FileJobProgress {
    private val lock = Any()
    private val handler = Handler(Looper.getMainLooper())
    private val activeSnapshots = LinkedHashMap<Int, FileJobProgressSnapshot>()
    private val mutableLiveData = MutableLiveData<List<FileJobProgressSnapshot>>(emptyList())
    private var deliveryQueued = false

    val liveData: LiveData<List<FileJobProgressSnapshot>> = mutableLiveData

    fun register(snapshot: FileJobProgressSnapshot) {
        synchronized(lock) {
            activeSnapshots[snapshot.id] = snapshot.normalized()
            postLatestStateLocked()
        }
    }

    fun update(snapshot: FileJobProgressSnapshot) {
        synchronized(lock) {
            if (snapshot.id !in activeSnapshots) {
                return
            }
            activeSnapshots[snapshot.id] = snapshot.normalized()
            postLatestStateLocked()
        }
    }

    fun remove(id: Int) {
        synchronized(lock) {
            if (activeSnapshots.remove(id) != null) {
                postLatestStateLocked()
            }
        }
    }

    private fun FileJobProgressSnapshot.normalized(): FileJobProgressSnapshot {
        if (max > 0) {
            return copy(progress = progress.coerceIn(0, max))
        }
        return copy(max = 0, progress = 0, indeterminate = true)
    }

    private fun postLatestStateLocked() {
        if (deliveryQueued) {
            return
        }
        deliveryQueued = true
        handler.post {
            synchronized(lock) {
                deliveryQueued = false
                mutableLiveData.value = activeSnapshots.values.toList()
            }
        }
    }
}
