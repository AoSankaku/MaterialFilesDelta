/*
 * Copyright (c) 2026 Material Files contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.sync

import android.content.Context
import android.text.format.DateFormat
import android.view.LayoutInflater
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.Calendar
import java.util.Date
import me.zhanghai.android.files.R
import me.zhanghai.android.files.databinding.SyncScheduleAnchorInputBinding

internal fun scheduleAnchorLabel(context: Context, anchorMillis: Long?): String {
    if (anchorMillis == null) return context.getString(R.string.sync_schedule_anchor_since_last_sync)
    val date = Date(anchorMillis)
    val dateLabel = DateFormat.getDateFormat(context).format(date)
    val timeLabel = DateFormat.getTimeFormat(context).format(date)
    return "$dateLabel $timeLabel"
}

internal fun SyncTask.scheduleAnchorSummary(context: Context, globalAnchorMillis: Long?): String =
    if (!scheduleAnchorOverride) {
        context.getString(
            R.string.sync_schedule_anchor_use_global,
            scheduleAnchorLabel(context, globalAnchorMillis)
        )
    } else {
        scheduleAnchorLabel(context, scheduleAnchorMillis)
    }

internal fun Fragment.showScheduleAnchorPicker(
    anchorMillis: Long?, onSelected: (Long) -> Unit
) {
    val context = requireContext()
    val binding = SyncScheduleAnchorInputBinding.inflate(LayoutInflater.from(context))
    val initialMillis = (anchorMillis ?: System.currentTimeMillis())
        .coerceIn(0L, SyncSchedulePolicy.MAX_ANCHOR_MILLIS)
    val initialCalendar = Calendar.getInstance().apply { timeInMillis = initialMillis }
    binding.scheduleAnchorDatePicker.apply {
        calendarViewShown = false
        minDate = 0L
        maxDate = SyncSchedulePolicy.MAX_ANCHOR_MILLIS
        updateDate(
            initialCalendar.get(Calendar.YEAR),
            initialCalendar.get(Calendar.MONTH),
            initialCalendar.get(Calendar.DAY_OF_MONTH)
        )
    }
    binding.scheduleAnchorTimePicker.apply {
        setIs24HourView(DateFormat.is24HourFormat(context))
        hour = initialCalendar.get(Calendar.HOUR_OF_DAY)
        minute = initialCalendar.get(Calendar.MINUTE)
    }
    binding.scheduleAnchorError.visibility = View.GONE
    val dialog = MaterialAlertDialogBuilder(context)
        .setTitle(R.string.sync_schedule_anchor_title)
        .setView(binding.root)
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(android.R.string.ok, null)
        .create()
    dialog.setOnShowListener {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            // Spinner widgets commit text typed into their child fields when focus is cleared.
            binding.scheduleAnchorDatePicker.clearFocus()
            binding.scheduleAnchorTimePicker.clearFocus()
            val calendar = Calendar.getInstance().apply {
                isLenient = false
                clear()
                set(
                    binding.scheduleAnchorDatePicker.year,
                    binding.scheduleAnchorDatePicker.month,
                    binding.scheduleAnchorDatePicker.dayOfMonth,
                    binding.scheduleAnchorTimePicker.hour,
                    binding.scheduleAnchorTimePicker.minute,
                    0
                )
                set(Calendar.MILLISECOND, 0)
            }
            val selectedMillis = runCatching { calendar.timeInMillis }.getOrNull()
            if (selectedMillis == null || selectedMillis !in 0L..SyncSchedulePolicy.MAX_ANCHOR_MILLIS) {
                binding.scheduleAnchorError.setText(R.string.sync_schedule_anchor_date_time_invalid)
                binding.scheduleAnchorError.visibility = View.VISIBLE
                return@setOnClickListener
            }
            onSelected(selectedMillis)
            dialog.dismiss()
        }
    }
    dialog.showWithLifecycle(viewLifecycleOwner)
}
