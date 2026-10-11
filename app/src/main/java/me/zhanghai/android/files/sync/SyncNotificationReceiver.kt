package me.zhanghai.android.files.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import me.zhanghai.android.files.app.StartupRecovery

/** Receives the Pause action shown by a running folder-sync notification. */
class SyncNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_PAUSE || StartupRecovery.shouldRecover || !SyncManager.isInitialized) return
        val id = intent.getStringExtra(EXTRA_ID)?.takeIf { it.isNotEmpty() } ?: return
        SyncManager.pauseFromNotification(id)
    }

    companion object {
        const val ACTION_PAUSE = "me.zhanghai.android.files.sync.action.PAUSE_FROM_NOTIFICATION"
        const val EXTRA_ID = "sync_notification_task_id"
    }
}
