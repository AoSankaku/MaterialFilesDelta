/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.content.Context
import android.text.format.Formatter
import me.zhanghai.android.files.R

/** Shared by both app screens and notifications, including progress within a large file. */
internal data class SyncProgressPresentation(
    val summary: String,
    val details: String? = null,
    val progress: Int? = null,
    val remainingText: String? = null
) {
    val text: String get() = listOfNotNull(summary, details, remainingText).joinToString("\n")

    companion object {
        const val PROGRESS_MAX = 1000

        fun from(context: Context, record: SyncRecord): SyncProgressPresentation {
            val progress = fromProgress(context, record)
            return progress.copy(
                details = when {
                    record.status == SyncStatus.SYNCING ->
                        listOfNotNull(progress.details, context.getString(R.string.sync_eta_final_check_follows))
                            .joinToString("\n")
                    record.status == SyncStatus.SCANNING && record.detail == "checking_resolution" &&
                        record.scanProgress?.finalCheck != true ->
                        listOfNotNull(progress.details, context.getString(R.string.sync_checking_resolution))
                            .joinToString("\n")
                    else -> progress.details
                },
                remainingText = remainingText(context, record)
            )
        }

        private fun fromProgress(context: Context, record: SyncRecord): SyncProgressPresentation {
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

        private fun remainingText(context: Context, record: SyncRecord): String {
            val scan = record.scanProgress?.takeIf { record.status == SyncStatus.SCANNING }
            val phase = context.getString(when {
                record.status == SyncStatus.SYNCING -> R.string.sync_eta_transfer_phase
                scan?.finalCheck == true -> R.string.sync_eta_final_phase
                else -> R.string.sync_eta_scan_phase
            })
            if (scan?.finished == true) return context.getString(R.string.sync_eta_finished, phase)
            if (scan?.stage == SyncScanStage.DISCOVERING) {
                return context.getString(R.string.sync_eta_collecting, phase)
            }
            val remaining = record.estimatedRemainingMillis?.takeIf { it >= 0 }
                ?: return context.getString(R.string.sync_eta_estimating, phase)
            return context.getString(R.string.sync_eta_remaining, phase, formatRemaining(context, remaining))
        }

        internal fun formatRemaining(context: Context, millis: Long): String {
            if (millis <= 0) return context.getString(R.string.sync_eta_finishing)
            if (millis < 60_000) return context.getString(R.string.sync_eta_under_minute)
            val minutes = millis / 60_000 + if (millis % 60_000 > 0) 1 else 0
            if (minutes < 60) return context.resources.getQuantityString(R.plurals.sync_eta_minutes,
                minutes.toInt(), minutes)
            if (minutes < 24 * 60) {
                val hours = minutes / 60
                val remainder = minutes % 60
                return if (remainder == 0L) context.getString(R.string.sync_eta_hours, hours)
                else context.getString(R.string.sync_eta_hours_minutes, hours, remainder)
            }
            val hours = minutes / 60 + if (minutes % 60 > 0) 1 else 0
            return if (hours % 24 == 0L) context.getString(R.string.sync_eta_days, hours / 24)
            else context.getString(R.string.sync_eta_days_hours, hours / 24, hours % 24)
        }
    }
}
