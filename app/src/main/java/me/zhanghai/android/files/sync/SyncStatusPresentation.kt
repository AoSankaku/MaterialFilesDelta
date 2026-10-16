/*
 * Copyright (c) 2026 Material Files contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.sync

import android.content.Context
import me.zhanghai.android.files.R

internal object SyncStatusPresentation {
    fun resultLabel(context: Context, record: SyncRecord): String = context.getString(
        resultLabelResource(record)
    )

    fun scheduleLabel(context: Context, task: SyncTask, settings: SyncSettings): String =
        context.getString(
            when {
                !task.enabled -> R.string.sync_status_schedule_off
                task.intervalMinutes == 0 -> R.string.sync_schedule_manual_only
                !task.isBackgroundEnabled(settings.backgroundEnabled) ->
                    R.string.sync_schedule_background_off
                else -> R.string.sync_schedule_on
            }
        )

    private fun resultLabelResource(record: SyncRecord): Int = when {
        record.status == SyncStatus.ERROR && record.detail == "ambiguous_unicode_name" ->
            R.string.sync_status_filename_collision
        record.status == SyncStatus.PAUSED && record.detail == "recovery_required" ->
            R.string.sync_status_recovery_required
        record.status == SyncStatus.PAUSED && record.detail == "plan_changed" ->
            R.string.sync_status_plan_changed
        record.detail == "mobile_data" &&
            (record.status == SyncStatus.IDLE || record.status == SyncStatus.PAUSED) ->
            R.string.sync_status_mobile_data
        record.status == SyncStatus.PAUSED && !record.task.enabled &&
            record.detail.isEmpty() && record.lastRunMillis > 0 ->
            R.string.sync_status_previous_result_unavailable
        else -> when (record.status) {
            SyncStatus.IDLE -> R.string.sync_status_idle
            SyncStatus.SCANNING -> R.string.sync_status_scanning
            SyncStatus.SYNCING -> R.string.sync_status_syncing
            SyncStatus.COMPLETE -> R.string.sync_status_complete
            SyncStatus.PAUSED -> R.string.sync_status_paused
            SyncStatus.CONFLICT -> R.string.sync_status_conflict
            SyncStatus.DELETION_REVIEW -> R.string.sync_status_deletion_review
            SyncStatus.ERROR -> R.string.sync_status_error
        }
    }
}
