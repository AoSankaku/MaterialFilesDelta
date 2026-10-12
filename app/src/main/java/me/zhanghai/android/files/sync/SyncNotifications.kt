package me.zhanghai.android.files.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import me.zhanghai.android.files.R

internal object SyncNotifications {
    const val PROGRESS_CHANNEL = "folder_sync_progress"
    const val ATTENTION_CHANNEL = "folder_sync_attention"
    const val FOREGROUND_ID = 0x73790001
    private const val JOB_PROGRESS_ID = 0x73790002
    private const val ATTENTION_ID = 0x73790003
    private const val PAUSED_ID = 0x73790004
    private const val BYTE_PROGRESS_MAX = 1000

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

    fun progress(context: Context, record: SyncRecord? = null): Notification {
        val scan = record?.takeIf { it.status == SyncStatus.SCANNING }
            ?.let { SyncScanPresentation.from(context, it) }
        val totalBytes = record?.takeIf { it.status == SyncStatus.SYNCING }?.totalBytes ?: 0
        val bytes = (record?.bytes ?: 0).coerceIn(0, totalBytes.coerceAtLeast(0))
        // Scale Long byte counts to the notification's Int range without overflowing.
        val byteProgress = if (totalBytes > 0) {
            (bytes.toDouble() / totalBytes * BYTE_PROGRESS_MAX).toInt()
                .coerceIn(0, if (bytes < totalBytes) BYTE_PROGRESS_MAX - 1 else BYTE_PROGRESS_MAX)
        } else null
        val text = when {
            record?.status == SyncStatus.PAUSED && record.detail == "pausing" ->
                context.getString(R.string.sync_notification_pausing)
            scan != null -> scan.summary
            record?.status != SyncStatus.SYNCING -> if (record?.status == SyncStatus.SCANNING && record.bytes > 0) {
                context.getString(R.string.sync_notification_scanning_bytes,
                    Formatter.formatFileSize(context, record.bytes))
            } else context.getString(R.string.sync_notification_scanning)
            byteProgress != null -> context.getString(R.string.sync_notification_transferring_progress,
                byteProgress / 10, Formatter.formatFileSize(context, bytes),
                Formatter.formatFileSize(context, totalBytes))
            record.total > 0 -> context.getString(R.string.sync_notification_copying_progress,
                record.completed, record.total)
            else -> context.getString(R.string.sync_notification_copying)
        }
        return NotificationCompat.Builder(context, PROGRESS_CHANNEL)
            .setSmallIcon(R.drawable.notification_icon)
            .setContentTitle(record?.task?.name ?: context.getString(R.string.sync_title))
            .setContentText(text)
            .apply {
                if (scan?.details != null) {
                    setStyle(NotificationCompat.BigTextStyle().bigText(scan.text))
                } else if (byteProgress != null && record != null && record.total > 0) {
                    val operations = context.getString(R.string.sync_notification_copying_progress,
                        record.completed, record.total)
                    setStyle(NotificationCompat.BigTextStyle().bigText("$text\n$operations"))
                }
            }
            .setContentIntent(open(context))
            .apply {
                record?.takeIf { it.status in setOf(SyncStatus.SCANNING, SyncStatus.SYNCING) }?.let {
                    addAction(R.drawable.video_control_pause, context.getString(R.string.sync_pause),
                        pausePendingIntent(context, it.task.id))
                }
            }
            .setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .apply {
                when {
                    scan?.progress != null -> setProgress(SyncScanPresentation.PROGRESS_MAX, scan.progress, false)
                    byteProgress != null -> setProgress(BYTE_PROGRESS_MAX, byteProgress, false)
                    record?.status == SyncStatus.SYNCING && record.total > 0 ->
                        setProgress(record.total, record.completed, false)
                    else -> setProgress(0, 0, true)
                }
            }
            .build()
    }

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

    fun attention(context: Context, record: SyncRecord?, allowResume: Boolean = false) {
        record ?: return
        if (record.status == SyncStatus.PAUSED && isNotificationResumable(record)) {
            clearAttention(context, record.task.id)
            if (allowResume) paused(context, record)
            return
        }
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

    fun paused(context: Context, record: SyncRecord) {
        if (!isNotificationResumable(record) || !SyncManager.notificationsAllowed(context)) return
        val notification = NotificationCompat.Builder(context, PROGRESS_CHANNEL)
            .setSmallIcon(R.drawable.notification_icon)
            .setContentTitle(record.task.name)
            .setContentText(context.getString(R.string.sync_notification_paused))
            .setContentIntent(open(context))
            .addAction(android.R.drawable.ic_media_play, context.getString(R.string.sync_resume),
                resumePendingIntent(context, record.task.id))
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()
        try {
            NotificationManagerCompat.from(context).notify("sync:${record.task.id}", PAUSED_ID, notification)
        } catch (_: SecurityException) { }
    }

    fun clearPaused(context: Context, id: String) {
        NotificationManagerCompat.from(context).cancel("sync:$id", PAUSED_ID)
    }

    internal fun isNotificationResumable(record: SyncRecord): Boolean =
        record.status == SyncStatus.PAUSED && record.task.enabled &&
            record.detail !in setOf("recovery_required", "plan_changed", "callback_failed", "pausing")

    private fun pausePendingIntent(context: Context, id: String): PendingIntent {
        val intent = Intent(context, SyncNotificationReceiver::class.java)
            .setAction(SyncNotificationReceiver.ACTION_PAUSE)
            .setData(controlUri(SyncNotificationReceiver.ACTION_PAUSE, id))
            .putExtra(SyncNotificationReceiver.EXTRA_ID, id)
        return PendingIntent.getBroadcast(context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun resumePendingIntent(context: Context, id: String): PendingIntent {
        val intent = Intent(context, SyncForegroundService::class.java)
            .setAction(SyncForegroundService.ACTION_RESUME)
            .setData(controlUri(SyncForegroundService.ACTION_RESUME, id))
            .putExtra(SyncForegroundService.EXTRA_ID, id)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= 26) PendingIntent.getForegroundService(context, 0, intent, flags)
            else PendingIntent.getService(context, 0, intent, flags)
    }

    private fun controlUri(action: String, id: String): Uri = Uri.Builder()
        .scheme("materialfiles-sync")
        .authority("notification")
        .appendPath(action.substringAfterLast('.').lowercase())
        .appendPath(id)
        .build()

    private fun open(context: Context): PendingIntent = PendingIntent.getActivity(context, 0,
        Intent(context, SyncActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
}
