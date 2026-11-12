/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.archive

import android.os.Handler
import android.os.Looper
import android.util.Log
import java8.nio.file.Path

/** Main-thread notifications for accepted or undone per-archive filename-encoding choices. */
internal object ArchiveNameEncodingNotifications {
    private val lock = Any()
    private val handler = Handler(Looper.getMainLooper())
    private var nextRegistrationId = 0L
    private val listeners = LinkedHashMap<(Path) -> Unit, Long>()

    fun addListener(listener: (Path) -> Unit) {
        synchronized(lock) {
            if (listener !in listeners) {
                listeners[listener] = ++nextRegistrationId
            }
        }
    }

    fun removeListener(listener: (Path) -> Unit) {
        synchronized(lock) {
            listeners.remove(listener)
        }
    }

    fun post(root: Path) {
        val recipients = synchronized(lock) { listeners.toList() }
        handler.post {
            recipients.forEach { (listener, registrationId) ->
                val stillRegistered = synchronized(lock) {
                    listeners[listener] == registrationId
                }
                if (stillRegistered) {
                    try {
                        listener(root)
                    } catch (exception: Exception) {
                        Log.e(TAG, "Archive name encoding listener failed", exception)
                    }
                }
            }
        }
    }

    private const val TAG = "ArchiveNameEncodingNotifications"
}
