package me.zhanghai.android.files.sync

import java.util.concurrent.atomic.AtomicBoolean

/** A user pause cannot be undone by a later scheduler or consent cancellation. */
internal class SyncCancellationPolicy {
    private val explicitPause = AtomicBoolean()
    private val retryRequested = AtomicBoolean()
    val retryAllowed: Boolean get() = retryRequested.get() && !explicitPause.get()

    fun cancel(retryAllowed: Boolean) {
        if (retryAllowed) retryRequested.set(true) else explicitPause.set(true)
    }
}
