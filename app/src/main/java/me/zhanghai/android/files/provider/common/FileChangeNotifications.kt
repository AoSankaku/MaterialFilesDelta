/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.common

import android.os.Handler
import android.os.Looper
import android.util.Log
import java8.nio.file.Path

/** Publishes successful app-owned entry mutations to listeners on the main thread. */
object FileChangeNotifications {
    private val lock = Any()
    private val listeners = LinkedHashSet<(Path, Boolean) -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val notificationSuppression = ThreadLocal<Int>()

    fun addListener(listener: (Path, Boolean) -> Unit) {
        synchronized(lock) { listeners += listener }
    }

    fun removeListener(listener: (Path, Boolean) -> Unit) {
        synchronized(lock) { listeners -= listener }
    }

    /** The entry was removed. */
    fun removed(path: Path) = notify(path, isRemoved = true)

    /** The entry was created, modified, or copied into place. */
    fun changed(path: Path) = notify(path, isRemoved = false)

    private fun notify(path: Path, isRemoved: Boolean) {
        if ((notificationSuppression.get() ?: 0) != 0) return
        synchronized(lock) {
            val eventListeners = listeners.toList()
            if (eventListeners.isEmpty()) return
            // Posting under the same lock keeps the main-thread order consistent with the order
            // mutations were recorded by concurrent worker threads.
            mainHandler.post {
                eventListeners.forEach { listener ->
                    val isRegistered = synchronized(lock) { listener in listeners }
                    if (!isRegistered) return@forEach
                    try {
                        listener(path, isRemoved)
                    } catch (exception: Exception) {
                        Log.e(TAG, "File change listener failed", exception)
                    }
                }
            }
        }
    }

    /** Suppresses per-step notifications while a multi-step operation reconciles its result. */
    internal fun <T> withoutNotifications(block: () -> T): T {
        val previous = notificationSuppression.get() ?: 0
        notificationSuppression.set(previous + 1)
        try {
            return block()
        } finally {
            if (previous == 0) {
                notificationSuppression.remove()
            } else {
                notificationSuppression.set(previous)
            }
        }
    }

    private const val TAG = "FileChangeNotifications"
}
