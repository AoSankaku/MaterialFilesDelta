/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.fileaction

import android.os.Handler
import android.os.Looper
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.provider.archive.ArchiveNameEncodingRequiredException
import me.zhanghai.android.files.provider.archive.archiveHasNameEncodingDecision
import kotlin.coroutines.resume

class ArchiveNameEncodingPrompt(private val fragment: Fragment) {
    private val mutex = Mutex()

    suspend fun request(error: Throwable): Boolean {
        val request = findRequest(error) ?: return false
        return mutex.withLock {
            if (request.path.archiveHasNameEncodingDecision) return@withLock true
            withContext(Dispatchers.Main.immediate) {
                if (!fragment.isAdded || !awaitResumed()) return@withContext false
                if (request.path.archiveHasNameEncodingDecision) true else awaitChoice(request)
            }
        }
    }

    private suspend fun awaitResumed(): Boolean = suspendCancellableCoroutine { continuation ->
        val observer = object : LifecycleEventObserver {
            override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
                when (event) {
                    Lifecycle.Event.ON_RESUME, Lifecycle.Event.ON_DESTROY -> {
                        source.lifecycle.removeObserver(this)
                        if (continuation.isActive) continuation.resume(event == Lifecycle.Event.ON_RESUME)
                    }
                    else -> {}
                }
            }
        }
        continuation.invokeOnCancellation { fragment.lifecycle.removeObserver(observer) }
        if (fragment.lifecycle.currentState == Lifecycle.State.DESTROYED) {
            continuation.resume(false)
        } else {
            fragment.lifecycle.addObserver(observer)
            if (continuation.isActive &&
                fragment.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                fragment.lifecycle.removeObserver(observer)
                continuation.resume(true)
            }
        }
    }

    private suspend fun awaitChoice(request: ArchiveNameEncodingRequiredException): Boolean =
        suspendCancellableCoroutine { continuation ->
            if (!fragment.isAdded || fragment.childFragmentManager.isStateSaved) {
                continuation.resume(false)
                return@suspendCancellableCoroutine
            }
            val token = nextToken.incrementAndGet()
            val dialog = ArchiveNameEncodingDialogFragment.showInline(fragment, request, token) {
                if (continuation.isActive) continuation.resume(it)
            }
            if (dialog == null) {
                continuation.resume(false)
                return@suspendCancellableCoroutine
            }
            continuation.invokeOnCancellation {
                Handler(Looper.getMainLooper()).post { dialog.cancelRequest(token) }
            }
        }

    companion object {
        private val nextToken = AtomicLong()
        fun findRequest(error: Throwable?): ArchiveNameEncodingRequiredException? =
            ArchiveNameEncodingRequiredException.find(error)
    }
}
