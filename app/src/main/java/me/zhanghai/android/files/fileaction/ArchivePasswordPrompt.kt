/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.fileaction

import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicLong
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.provider.archive.ArchivePasswordRequiredException
import kotlin.coroutines.resume

/** Coordinates archive password prompts for one visible screen and retries. */
class ArchivePasswordPrompt(private val fragment: Fragment) {
    private val mutex = Mutex()
    private val passwordVersions = mutableMapOf<Path, Int>()
    private val acceptedPasswords = mutableMapOf<Path, Int>()

    suspend fun request(error: Throwable): Boolean {
        val passwordError = findPasswordRequest(error) ?: return false
        val target = passwordError.path.root ?: passwordError.path
        val versionAtRequest = synchronized(passwordVersions) { passwordVersions[target] ?: 0 }
        return mutex.withLock {
            if (synchronized(passwordVersions) { passwordVersions[target] ?: 0 } >
                versionAtRequest
            ) return@withLock true
            if (!withContext(Dispatchers.Main.immediate) { fragment.awaitResumed() }) {
                return@withLock false
            }
            val previousAttempts = acceptedPasswords[target] ?: 0
            val message = if (previousAttempts > 0) {
                fragment.getString(R.string.file_action_archive_password_error_incorrect)
            } else {
                null
            }
            val accepted = withContext(Dispatchers.Main.immediate) {
                fragment.awaitPassword(target, message, nextRequestToken.incrementAndGet())
            }
            if (accepted) {
                synchronized(passwordVersions) {
                    passwordVersions[target] = (passwordVersions[target] ?: 0) + 1
                    acceptedPasswords[target] = previousAttempts + 1
                }
            }
            accepted
        }
    }

    private suspend fun Fragment.awaitResumed(): Boolean = suspendCancellableCoroutine { continuation ->
        val observer = object : LifecycleEventObserver {
            override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
                when (event) {
                    Lifecycle.Event.ON_RESUME -> {
                        source.lifecycle.removeObserver(this)
                        if (continuation.isActive) continuation.resume(true)
                    }
                    Lifecycle.Event.ON_DESTROY -> {
                        source.lifecycle.removeObserver(this)
                        if (continuation.isActive) continuation.resume(false)
                    }
                    else -> {}
                }
            }
        }
        continuation.invokeOnCancellation { fragment.lifecycle.removeObserver(observer) }
        if (fragment.lifecycle.currentState == Lifecycle.State.DESTROYED) {
            continuation.resume(false)
            return@suspendCancellableCoroutine
        }
        fragment.lifecycle.addObserver(observer)
        if (continuation.isActive &&
            fragment.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        ) {
            fragment.lifecycle.removeObserver(observer)
            continuation.resume(true)
        }
    }

    private suspend fun Fragment.awaitPassword(
        path: Path,
        message: String?,
        requestToken: Long
    ): Boolean =
        suspendCancellableCoroutine { continuation ->
            if (!isAdded || childFragmentManager.isStateSaved) {
                continuation.resume(false)
                return@suspendCancellableCoroutine
            }
            val dialog = ArchivePasswordDialogFragment.showInline(
                this, path, message, requestToken
            ) { if (continuation.isActive) continuation.resume(it) }
            if (dialog == null) {
                continuation.resume(false)
                return@suspendCancellableCoroutine
            }
            continuation.invokeOnCancellation {
                val handler = android.os.Handler(android.os.Looper.getMainLooper())
                handler.post { dialog.cancelRequest(requestToken) }
            }
        }

    companion object {
        private const val MAX_CAUSES = 16
        private val nextRequestToken = AtomicLong()

        fun findPasswordRequest(error: Throwable?): ArchivePasswordRequiredException? {
            val visited = Collections.newSetFromMap(
                IdentityHashMap<Throwable, Boolean>()
            )
            var cause = error
            repeat(MAX_CAUSES) {
                val current = cause ?: return null
                if (!visited.add(current)) return null
                if (current is ArchivePasswordRequiredException) return current
                cause = current.cause
            }
            return null
        }
    }
}
