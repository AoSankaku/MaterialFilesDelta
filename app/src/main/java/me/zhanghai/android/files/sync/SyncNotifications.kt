package me.zhanghai.android.files.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import me.zhanghai.android.files.R

internal object SyncNotifications {
    const val PROGRESS_CHANNEL = "folder_sync_progress"
    const val ATTENTION_CHANNEL = "folder_sync_attention"
    const val FOREGROUND_ID = 0x73790001
    private const val JOB_PROGRESS_ID = 0x73790002
    private const val ATTENTION_ID = 0x73790003

    fun createChannels(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        context.getSystemService(NotificationManager::class.java).createNotificationChannels(listOf(
            NotificationChannel(PROGRESS_CHANNEL, context.getString(R.string.sync_progress_channel), NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(ATTENTION_CHANNEL, context.getString(R.string.sync_attention_channel), NotificationManager.IMPORTANCE_DEFAULT)
        ))
    }

    fun channelsAllowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 26) return true
        val manager = context.getSystemService(NotificationManager::class.java)
        return listOf(PROGRESS_CHANNEL, ATTENTION_CHANNEL).all {
            manager.getNotificationChannel(it)?.importance != NotificationManager.IMPORTANCE_NONE
        }
    }

    fun progress(context: Context, record: SyncRecord? = null): Notification =
        NotificationCompat.Builder(context, PROGRESS_CHANNEL)
            .setSmallIcon(R.drawable.notification_icon)
            .setContentTitle(record?.task?.name ?: context.getString(R.string.sync_title))
            .setContentText(when {
                record?.status != SyncStatus.SYNCING -> context.getString(R.string.sync_notification_scanning)
                record.total > 0 -> context.getString(R.string.sync_notification_copying_progress,
                    record.completed, record.total)
                else -> context.getString(R.string.sync_notification_copying)
            })
            .setContentIntent(open(context))
            .setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setProgress(record?.total ?: 0, record?.completed ?: 0, record == null || record.total == 0)
            .build()

    fun backgroundProgress(context: Context, record: SyncRecord?) {
        record ?: return
        if (record.status !in setOf(SyncStatus.SCANNING, SyncStatus.SYNCING)) {
            clearProgress(context, record.task.id)
            return
        }
        if (!SyncManager.notificationsAllowed(context)) return
        try {
            NotificationManagerCompat.from(context).notify("sync-progress:${record.task.id}", JOB_PROGRESS_ID, progress(context, record))
        } catch (_: SecurityException) { }
    }

    fun clearProgress(context: Context, id: String) {
        NotificationManagerCompat.from(context).cancel("sync-progress:$id", JOB_PROGRESS_ID)
    }

    fun attention(context: Context, record: SyncRecord?) {
        record ?: return
        val messageRes = when (record.status) {
            SyncStatus.DELETION_REVIEW -> R.string.sync_notification_deletions
            SyncStatus.CONFLICT -> R.string.sync_notification_conflict
            SyncStatus.ERROR -> R.string.sync_notification_error
            SyncStatus.PAUSED -> if (record.detail in setOf("recovery_required", "plan_changed", "callback_failed"))
                R.string.sync_notification_error else { clearAttention(context, record.task.id); return }
            else -> { clearAttention(context, record.task.id); return }
        }
        if (!SyncManager.notificationsAllowed(context)) return
        val notification = NotificationCompat.Builder(context, ATTENTION_CHANNEL)
            .setSmallIcon(R.drawable.notification_icon).setContentTitle(record.task.name)
            .setContentText(context.getString(messageRes)).setContentIntent(open(context))
            .setAutoCancel(true).setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setCategory(NotificationCompat.CATEGORY_ERROR).build()
        try {
            NotificationManagerCompat.from(context).notify("sync:${record.task.id}", ATTENTION_ID, notification)
        } catch (_: SecurityException) { }
    }

    fun clearAttention(context: Context, id: String) {
        NotificationManagerCompat.from(context).cancel("sync:$id", ATTENTION_ID)
    }

    private fun open(context: Context): PendingIntent = PendingIntent.getActivity(context, 0,
        Intent(context, SyncActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
}
