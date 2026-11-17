/* Copyright (c) 2026 Cryptomator vault integration contributors. */

package me.zhanghai.android.files.cryptomator

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Handles the explicit lock action shown on an unlocked-vault notification. */
class CryptomatorLockReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_LOCK) return
        CryptomatorSessions.forApplication(context.applicationContext as android.app.Application).lockAll()
    }

    companion object {
        const val ACTION_LOCK = "me.zhanghai.android.files.cryptomator.action.LOCK_VAULTS"
    }
}
