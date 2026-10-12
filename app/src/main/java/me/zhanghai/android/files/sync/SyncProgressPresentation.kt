/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.content.Context
import android.text.format.Formatter
import me.zhanghai.android.files.R

/** Shared by both app screens and notifications, including progress within a large file. */
internal data class SyncProgressPresentation(
    val summary: String,
    val details: String? = null,
    val progress: Int? = null
) {
    val text: String get() = details?.let { "$summary\n$it" } ?: summary

    companion object {
        const val PROGRESS_MAX = 1000

        fun from(context: Context, record: SyncRecord): SyncProgressPresentation {
            if (record.status == SyncStatus.SCANNING) {
                val scan = SyncScanPresentation.from(context, record)
                return SyncProgressPresentation(scan.summary, scan.details, scan.progress)
            }
            val totalBytes = record.totalBytes.coerceAtLeast(0)
            val bytes = record.bytes.coerceIn(0, totalBytes)
            if (totalBytes > 0) {
                val progress = (bytes.toDouble() / totalBytes * PROGRESS_MAX).toInt()
                    .coerceIn(0, if (bytes < totalBytes) PROGRESS_MAX - 1 else PROGRESS_MAX)
                return SyncProgressPresentation(
                    context.getString(R.string.sync_notification_transferring_progress,
                        progress / 10, Formatter.formatFileSize(context, bytes),
                        Formatter.formatFileSize(context, totalBytes)),
                    record.takeIf { it.total > 0 }?.let {
                        context.getString(R.string.sync_notification_copying_progress,
                            it.completed.coerceIn(0, it.total), it.total)
                    },
                    progress
                )
            }
            if (record.total > 0) {
                val completed = record.completed.coerceIn(0, record.total)
                val progress = (completed.toLong() * PROGRESS_MAX / record.total).toInt()
                return SyncProgressPresentation(
                    context.getString(R.string.sync_progress_operations_percent,
                        progress / 10, completed, record.total),
                    context.getString(R.string.sync_progress_bytes,
                        Formatter.formatFileSize(context, bytes), Formatter.formatFileSize(context, totalBytes)),
                    progress
                )
            }
            return SyncProgressPresentation(context.getString(R.string.sync_notification_copying))
        }
    }
}
