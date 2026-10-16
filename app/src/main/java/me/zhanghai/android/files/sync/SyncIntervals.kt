/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.content.Context
import android.view.View
import me.zhanghai.android.files.R
import me.zhanghai.android.files.databinding.SyncIntervalInputBinding
import me.zhanghai.android.files.util.hideTextInputLayoutErrorOnTextChange

internal sealed interface SyncIntervalInput {
    data class Valid(val minutes: Int) : SyncIntervalInput

    enum class Error : SyncIntervalInput {
        INVALID_NUMBER,
        MINUTES_RANGE,
        TOO_SHORT,
        TOO_LARGE
    }
}

internal object SyncIntervals {
    val PRESETS = listOf(15, 30, 60, 120, 360, 720, 1440, 4320, 0)
    val CUSTOM_INDEX: Int = PRESETS.size

    fun isValid(minutes: Int): Boolean = minutes == 0 || minutes >= MINIMUM_MINUTES

    fun selectedPosition(minutes: Int): Int = PRESETS.indexOf(minutes).takeIf { it >= 0 }
        ?: CUSTOM_INDEX

    fun label(context: Context, minutes: Int): String = when (minutes) {
        0 -> context.getString(R.string.sync_interval_none)
        15 -> context.getString(R.string.sync_interval_15_minutes)
        30 -> context.getString(R.string.sync_interval_30_minutes)
        60 -> context.getString(R.string.sync_interval_1_hour)
        120 -> context.getString(R.string.sync_interval_2_hours)
        360 -> context.getString(R.string.sync_interval_6_hours)
        720 -> context.getString(R.string.sync_interval_12_hours)
        1440 -> context.getString(R.string.sync_interval_24_hours)
        4320 -> context.getString(R.string.sync_interval_72_hours)
        else -> if (minutes >= MINIMUM_MINUTES) formatDuration(context, minutes)
            else context.getString(R.string.sync_interval_15_minutes)
    }

    fun parse(hours: String, minutes: String): SyncIntervalInput {
        val parsedHours = parseWholeNumber(hours)
            ?: return parseNumberError(hours)
        val parsedMinutes = parseWholeNumber(minutes)
            ?: return parseNumberError(minutes)
        if (parsedHours < 0) return SyncIntervalInput.Error.INVALID_NUMBER
        if (parsedMinutes < 0 || parsedMinutes > 59) return SyncIntervalInput.Error.MINUTES_RANGE
        if (parsedHours > (Int.MAX_VALUE.toLong() - parsedMinutes) / MINUTES_PER_HOUR) {
            return SyncIntervalInput.Error.TOO_LARGE
        }
        val totalMinutes = parsedHours * MINUTES_PER_HOUR + parsedMinutes
        if (totalMinutes < MINIMUM_MINUTES) return SyncIntervalInput.Error.TOO_SHORT
        return SyncIntervalInput.Valid(totalMinutes.toInt())
    }

    private fun parseWholeNumber(value: String): Long? {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return 0L
        return trimmed.toLongOrNull()
    }

    private fun parseNumberError(value: String): SyncIntervalInput.Error {
        val trimmed = value.trim()
        return if (trimmed.isNotEmpty() && trimmed.all(Char::isDigit)) {
            SyncIntervalInput.Error.TOO_LARGE
        } else {
            SyncIntervalInput.Error.INVALID_NUMBER
        }
    }

    private fun formatDuration(context: Context, minutes: Int): String {
        val hours = minutes / MINUTES_PER_HOUR
        val remainderMinutes = minutes % MINUTES_PER_HOUR
        val hourLabel = if (hours == 0) null else context.resources.getQuantityString(
            R.plurals.sync_interval_hours, hours, hours
        )
        val minuteLabel = if (remainderMinutes == 0) null else context.resources.getQuantityString(
            R.plurals.sync_interval_minutes, remainderMinutes, remainderMinutes
        )
        return listOfNotNull(hourLabel, minuteLabel).joinToString(
            context.getString(R.string.sync_interval_duration_separator)
        )
    }

    const val MINIMUM_MINUTES = 15
    private const val MINUTES_PER_HOUR = 60
}

internal class SyncIntervalInputViews(private val binding: SyncIntervalInputBinding) {
    init {
        binding.intervalHoursEdit.hideTextInputLayoutErrorOnTextChange(binding.intervalHoursLayout)
        binding.intervalMinutesEdit.hideTextInputLayoutErrorOnTextChange(binding.intervalMinutesLayout)
    }

    fun setMinutes(minutes: Int) {
        binding.intervalHoursEdit.setText((minutes / 60).toString())
        binding.intervalMinutesEdit.setText((minutes % 60).toString())
    }

    fun parse(): SyncIntervalInput = SyncIntervals.parse(
        binding.intervalHoursEdit.text?.toString().orEmpty(),
        binding.intervalMinutesEdit.text?.toString().orEmpty()
    )

    fun showError(error: SyncIntervalInput.Error) {
        binding.intervalHoursLayout.error = null
        binding.intervalMinutesLayout.error = null
        val message = when (error) {
            SyncIntervalInput.Error.INVALID_NUMBER -> R.string.sync_interval_error_invalid_number
            SyncIntervalInput.Error.MINUTES_RANGE -> R.string.sync_interval_error_minutes_range
            SyncIntervalInput.Error.TOO_SHORT -> R.string.sync_interval_error_too_short
            SyncIntervalInput.Error.TOO_LARGE -> R.string.sync_interval_error_too_large
        }
        val hours = binding.intervalHoursEdit.text?.toString().orEmpty().trim()
        val target = when (error) {
            SyncIntervalInput.Error.INVALID_NUMBER -> if (hours.isNotEmpty() &&
                (hours.toLongOrNull() == null || hours.toLongOrNull()!! < 0)) {
                binding.intervalHoursLayout
            } else binding.intervalMinutesLayout
            SyncIntervalInput.Error.TOO_LARGE -> if (hours.toLongOrNull() == null ||
                hours.toLongOrNull()?.let { it > Int.MAX_VALUE / 60 } == true) {
                binding.intervalHoursLayout
            } else binding.intervalMinutesLayout
            SyncIntervalInput.Error.MINUTES_RANGE, SyncIntervalInput.Error.TOO_SHORT ->
                binding.intervalMinutesLayout
        }
        target.error = binding.root.resources.getString(message)
    }

    fun setEnabled(enabled: Boolean) {
        binding.intervalHoursEdit.isEnabled = enabled
        binding.intervalMinutesEdit.isEnabled = enabled
    }

    fun clearErrors() {
        binding.intervalHoursLayout.error = null
        binding.intervalMinutesLayout.error = null
    }

    fun setVisible(visible: Boolean) {
        binding.root.visibility = if (visible) View.VISIBLE else View.GONE
    }
}
