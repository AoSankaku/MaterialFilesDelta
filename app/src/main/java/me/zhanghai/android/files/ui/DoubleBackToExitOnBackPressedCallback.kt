/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.ui

import android.os.SystemClock
import androidx.activity.OnBackPressedCallback

/** Confirms a root-level back action without replacing the host's normal back behavior. */
internal class DoubleBackToExitOnBackPressedCallback(
    private val showWarning: () -> Unit,
    private val onConfirmedBack: () -> Unit,
    private val clock: () -> Long = SystemClock::elapsedRealtime
) : OnBackPressedCallback(true) {
    private var firstBackAt: Long? = null

    override fun handleOnBackPressed() {
        val now = clock()
        val firstBackAt = firstBackAt
        if (firstBackAt != null && now - firstBackAt in 0L..<CONFIRM_TIMEOUT_MILLIS) {
            reset()
            isEnabled = false
            try {
                onConfirmedBack()
            } finally {
                isEnabled = true
            }
        } else {
            this.firstBackAt = now
            showWarning()
        }
    }

    fun reset() {
        firstBackAt = null
    }

    private companion object {
        const val CONFIRM_TIMEOUT_MILLIS = 2000L
    }
}
