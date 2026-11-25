/* Copyright (c) 2026 Cryptomator vault integration contributors. */

package me.zhanghai.android.files.cryptomator

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.NotificationIds
import me.zhanghai.android.files.filelist.FileListActivity

internal object CryptomatorSessionNotification {
    const val CHANNEL_ID = "cryptomator_sessions"

    fun createChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.cryptomator_sessions_notification_channel),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = context.getString(R.string.cryptomator_sessions_notification_channel_description)
                setShowBadge(false)
            }
        )
    }

    fun create(context: Context, lockPending: Boolean, unlockedCount: Int = 1): Notification {
        val contentIntent = Intent(Intent.ACTION_MAIN, null, context, FileListActivity::class.java)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            FileListActivity::class.java.hashCode(),
            contentIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val lockPendingIntent = PendingIntent.getBroadcast(
            context,
            CryptomatorLockReceiver::class.java.hashCode(),
            Intent(CryptomatorLockReceiver.ACTION_LOCK).setClass(context, CryptomatorLockReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val title = when (unlockedCount) {
            0 -> context.getString(R.string.cryptomator_sessions_notification_locked)
            1 -> context.getString(R.string.cryptomator_sessions_notification_title)
            else -> context.resources.getQuantityString(
                R.plurals.cryptomator_sessions_notification_count, unlockedCount, unlockedCount
            )
        }
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.notification_icon)
            .setContentTitle(title)
            .setContentIntent(contentPendingIntent)
            .apply {
                if (unlockedCount > 0) {
                    setContentText(context.getString(
                        if (lockPending) R.string.cryptomator_sessions_notification_waiting
                        else R.string.cryptomator_sessions_notification_text
                    ))
                    addAction(R.drawable.lock_icon_white_24dp,
                        context.getString(R.string.cryptomator_lock), lockPendingIntent)
                }
            }
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
    }
}
