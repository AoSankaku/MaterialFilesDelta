/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.content.Context
import android.text.format.Formatter
import me.zhanghai.android.files.R

internal data class SyncScanPresentation(
    val summary: String,
    val details: String? = null,
    val progress: Int? = null
) {
    val text: String get() = details?.let { "$summary\n$it" } ?: summary

    companion object {
        const val PROGRESS_MAX = 1000

        fun from(context: Context, record: SyncRecord): SyncScanPresentation {
            val scan = record.scanProgress ?: return SyncScanPresentation(
                if (record.bytes > 0) context.getString(R.string.sync_notification_scanning_bytes,
                    Formatter.formatFileSize(context, record.bytes))
                else context.getString(R.string.sync_notification_scanning)
            )
            val phase = context.getString(if (scan.finalCheck) R.string.sync_scan_final_check else R.string.sync_scan_initial_check)
            val side = context.getString(when (scan.side) {
                SyncSide.LEFT -> R.string.sync_side_left
                SyncSide.RIGHT -> R.string.sync_side_right
                null -> R.string.sync_scan_both_folders
            })
            if (scan.stage == SyncScanStage.DISCOVERING) {
                return SyncScanPresentation(
                    context.getString(R.string.sync_scan_discovering, phase, side),
                    context.getString(R.string.sync_scan_discovered_entries, scan.completedEntries.coerceAtLeast(0))
                )
            }
            val totalEntries = scan.totalEntries?.coerceAtLeast(0)
                ?: return SyncScanPresentation(context.getString(R.string.sync_scan_checking_unknown, phase, side))
            val progress = scaledProgress(scan)
                ?: return SyncScanPresentation(context.getString(R.string.sync_scan_checking_unknown, phase, side))
            val details = if (scan.totalBytes != null) {
                context.getString(R.string.sync_scan_checked_totals,
                    Formatter.formatFileSize(context, scan.checkedBytes.coerceIn(0, scan.totalBytes.coerceAtLeast(0))),
                    Formatter.formatFileSize(context, scan.totalBytes.coerceAtLeast(0)),
                    scan.completedEntries.coerceIn(0, totalEntries), totalEntries)
            } else context.getString(R.string.sync_progress_counts,
                scan.completedEntries.coerceIn(0, totalEntries), totalEntries)
            return SyncScanPresentation(
                context.getString(R.string.sync_scan_checking_percent, phase, progress / 10, side),
                details, progress
            )
        }

        /** Byte-weighted progress, with entry counts for empty files and folders. */
        fun scaledProgress(scan: SyncScanProgress): Int? {
            if (scan.stage != SyncScanStage.CHECKING) return null
            val totalEntries = scan.totalEntries?.coerceAtLeast(0) ?: return null
            val completedEntries = scan.completedEntries.coerceIn(0, totalEntries)
            val totalBytes = scan.totalBytes?.coerceAtLeast(0) ?: 0
            val checkedBytes = scan.checkedBytes.coerceIn(0, totalBytes)
            val complete = scan.finished && completedEntries == totalEntries && checkedBytes == totalBytes
            if (complete) return PROGRESS_MAX
            val fraction = if (totalBytes > 0) checkedBytes.toDouble() / totalBytes
                else if (totalEntries > 0) completedEntries.toDouble() / totalEntries else 0.0
            return (fraction * PROGRESS_MAX).toInt().coerceIn(0, PROGRESS_MAX - 1)
        }
    }
}
