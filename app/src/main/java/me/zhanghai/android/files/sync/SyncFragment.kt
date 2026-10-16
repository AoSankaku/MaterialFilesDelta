/*
 * Copyright (c) 2026 Material Files contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.sync

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.text.format.DateFormat
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java8.nio.file.Paths
import java.net.URI
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.databinding.SyncFragmentBinding
import me.zhanghai.android.files.databinding.SyncTaskItemBinding
import me.zhanghai.android.files.filelist.toUserFriendlyString
import me.zhanghai.android.files.util.showToast

class SyncFragment : Fragment() {
    private lateinit var binding: SyncFragmentBinding
    private val taskBindings = mutableMapOf<String, SyncTaskItemBinding>()
    private val pendingTaskChanges = mutableSetOf<String>()
    private var pendingBackgroundOptIn = false
    private var awaitingNotificationSettings = false
    private var isChangingBackgroundSetting = false
    private var isChangingMobileDataSetting = false

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(), ::onNotificationPermissionResult
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingBackgroundOptIn = savedInstanceState?.getBoolean(STATE_BACKGROUND_OPT_IN) == true
        awaitingNotificationSettings =
            savedInstanceState?.getBoolean(STATE_AWAITING_NOTIFICATION_SETTINGS) == true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_BACKGROUND_OPT_IN, pendingBackgroundOptIn)
        outState.putBoolean(STATE_AWAITING_NOTIFICATION_SETTINGS, awaitingNotificationSettings)
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View = SyncFragmentBinding.inflate(inflater, container, false).also { binding = it }.root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val activity = requireActivity() as AppCompatActivity
        activity.setSupportActionBar(binding.toolbar)
        activity.supportActionBar!!.setDisplayHomeAsUpEnabled(true)
        activity.title = getString(R.string.sync_title)

        binding.addTaskButton.setOnClickListener {
            startActivity(SyncTaskActivity.createIntent(requireContext()))
        }
        binding.backgroundSwitch.setOnCheckedChangeListener { _, checked ->
            if (!isChangingBackgroundSetting) onBackgroundSettingChanged(checked)
        }
        binding.blockMobileTwoWaySwitch.setOnCheckedChangeListener { _, checked ->
            if (!isChangingMobileDataSetting) onBlockMobileTwoWaySettingChanged(checked)
        }
        binding.bandwidthLimitButton.setOnClickListener { showBandwidthLimitDialog() }
        binding.scheduleAnchorButton.setOnClickListener { showGlobalScheduleAnchorChoices() }
        binding.notificationSettingsButton.setOnClickListener { openNotificationSettings() }
        binding.batterySettingsButton.setOnClickListener { openBatterySettings() }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { SyncManager.records.collect(::renderTasks) }
                launch { SyncManager.settings.collect(::renderGlobalSettings) }
            }
        }
        renderGlobalSettings(SyncManager.settings.value)
        renderBandwidthLimit(SyncManager.bandwidthLimitMbps)
    }

    override fun onResume() {
        super.onResume()
        if (view == null) return
        SyncManager.refresh()
        SyncManager.reschedule(requireContext())
        renderGlobalSettings(SyncManager.settings.value)
        renderBandwidthLimit(SyncManager.bandwidthLimitMbps)
        if (awaitingNotificationSettings) {
            awaitingNotificationSettings = false
            if (SyncManager.notificationsAllowed(requireContext()) && pendingBackgroundOptIn) {
                pendingBackgroundOptIn = false
                applyBackgroundSetting(true)
            } else {
                pendingBackgroundOptIn = false
            }
        }
    }

    override fun onDestroyView() {
        taskBindings.clear()
        super.onDestroyView()
    }

    private fun renderGlobalSettings(settings: SyncSettings) {
        isChangingBackgroundSetting = true
        binding.backgroundSwitch.isChecked = settings.backgroundEnabled
        isChangingBackgroundSetting = false
        isChangingMobileDataSetting = true
        binding.blockMobileTwoWaySwitch.isChecked = settings.blockMobileTwoWay
        isChangingMobileDataSetting = false
        binding.backgroundHelpText.setText(
            if (settings.backgroundEnabled && !SyncManager.notificationsAllowed(requireContext()))
                R.string.sync_notification_block_background else R.string.sync_background_help
        )
        binding.scheduleAnchorButton.text = getString(
            R.string.sync_schedule_anchor_summary,
            scheduleAnchorLabel(requireContext(), settings.scheduleAnchorMillis)
        )
        SyncManager.records.value.forEach { record ->
            taskBindings[record.task.id]?.let { renderTask(record, it) }
        }
    }

    private fun renderTasks(records: List<SyncRecord>) {
        renderSummary(records)
        binding.introText.isVisible = records.isEmpty()
        binding.emptyText.isVisible = records.isEmpty()
        val ids = records.mapTo(mutableSetOf()) { it.task.id }
        taskBindings.keys.filterNot(ids::contains).toList().forEach { id ->
            taskBindings.remove(id)?.root?.let(binding.tasksContainer::removeView)
        }
        for (record in records) {
            val taskBinding = taskBindings.getOrPut(record.task.id) {
                SyncTaskItemBinding.inflate(layoutInflater, binding.tasksContainer, false)
                    .also { binding.tasksContainer.addView(it.root) }
            }
            renderTask(record, taskBinding)
        }
    }

    private fun renderSummary(records: List<SyncRecord>) {
        val failed = records.count { it.status == SyncStatus.ERROR }
        val attention = records.count(::needsAttention)
        val running = records.count {
            it.status == SyncStatus.SCANNING || it.status == SyncStatus.SYNCING
        }
        val succeeded = records.count { it.status == SyncStatus.COMPLETE }
        val idle = records.size - failed - attention - running - succeeded
        val (label, icon, colorAttribute) = when {
            failed > 0 -> Triple(R.string.sync_summary_error, R.drawable.sync_status_error_24,
                androidx.appcompat.R.attr.colorError)
            attention > 0 -> Triple(R.string.sync_summary_attention, R.drawable.sync_status_attention_24,
                com.google.android.material.R.attr.colorSecondary)
            running > 0 -> Triple(R.string.sync_summary_running, R.drawable.sync_status_running_24,
                androidx.appcompat.R.attr.colorPrimary)
            records.isNotEmpty() && succeeded == records.size -> Triple(R.string.sync_summary_success,
                R.drawable.sync_status_success_24, com.google.android.material.R.attr.colorSecondary)
            else -> Triple(R.string.sync_summary_idle, R.drawable.sync_status_idle_24,
                com.google.android.material.R.attr.colorOnSurface)
        }
        binding.summaryIcon.setImageResource(icon)
        binding.summaryIcon.imageTintList = android.content.res.ColorStateList.valueOf(
            MaterialColors.getColor(binding.summaryIcon, colorAttribute)
        )
        binding.summaryTitle.setText(label)
        binding.summaryCounts.text = getString(
            R.string.sync_summary_counts, failed, attention, running, succeeded, idle
        )
        binding.summaryIcon.contentDescription = getString(label)
    }

    private fun renderTask(record: SyncRecord, item: SyncTaskItemBinding) {
        item.taskItemCard.setOnClickListener {
            startActivity(SyncTaskActivity.createIntent(requireContext(), record.task.id))
        }
        item.taskItemCard.contentDescription = getString(
            R.string.sync_task_open_content_description,
            record.task.name.ifBlank { getString(R.string.sync_title) }, statusText(record)
        )
        item.taskNameText.text = record.task.name.ifBlank { getString(R.string.sync_title) }
        item.taskEnabledSwitch.apply {
            setOnCheckedChangeListener(null)
            isChecked = record.task.enabled
            isEnabled = record.task.id !in pendingTaskChanges
            contentDescription = getString(R.string.sync_task_schedule_content_description,
                item.taskNameText.text)
            setOnCheckedChangeListener { _, enabled ->
                onTaskEnabledChanged(record.task.id, enabled)
            }
        }
        item.pathsText.text = getString(
            R.string.sync_task_paths, displayPath(record.task.leftUri), displayPath(record.task.rightUri)
        )
        item.modeText.text = getString(
            R.string.sync_task_mode_interval_anchor,
            getString(
                if (record.task.mode == SyncMode.ONE_WAY) R.string.sync_task_mode_interval_one_way
                else R.string.sync_task_mode_interval_two_way,
                intervalLabel(record.task.intervalMinutes)
            ),
            record.task.scheduleAnchorSummary(
                requireContext(), SyncManager.settings.value.scheduleAnchorMillis
            )
        )
        item.statusText.text = statusText(record)
        val running = record.status == SyncStatus.SCANNING || record.status == SyncStatus.SYNCING
        item.progress.isVisible = running
        item.progressText.isVisible = running
        if (running) {
            val progress = SyncProgressPresentation.from(requireContext(), record)
            item.progress.isIndeterminate = progress.progress == null
            if (progress.progress != null) {
                item.progress.max = SyncProgressPresentation.PROGRESS_MAX
                item.progress.progress = progress.progress
            }
            item.progressText.text = progress.text
            item.taskItemCard.contentDescription = getString(R.string.sync_task_open_content_description,
                item.taskNameText.text, progress.text)
        } else item.progressText.text = ""
        item.statusIcon.setImageResource(statusIcon(record))
        item.statusIcon.imageTintList = android.content.res.ColorStateList.valueOf(
            MaterialColors.getColor(item.statusIcon, statusColorAttribute(record))
        )
        item.lastRunText.text = if (record.lastRunMillis == 0L) {
            getString(R.string.sync_last_run_never)
        } else {
            getString(R.string.sync_last_run_short,
                DateFormat.getDateFormat(requireContext()).format(Date(record.lastRunMillis)) + " " +
                    DateFormat.getTimeFormat(requireContext()).format(Date(record.lastRunMillis)))
        }
    }

    private fun needsAttention(record: SyncRecord): Boolean =
        record.status == SyncStatus.CONFLICT ||
            record.status == SyncStatus.DELETION_REVIEW ||
            (record.status == SyncStatus.PAUSED &&
                (record.detail == "recovery_required" || record.detail == "plan_changed"))

    private fun onTaskEnabledChanged(id: String, enabled: Boolean) {
        if (!pendingTaskChanges.add(id)) return
        taskBindings[id]?.taskEnabledSwitch?.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { SyncManager.setTaskEnabled(id, enabled) }
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                if (view != null) showToast(R.string.sync_task_toggle_failed)
            } finally {
                pendingTaskChanges.remove(id)
                if (view != null) {
                    val record = SyncManager.records.value.find { it.task.id == id }
                    val item = taskBindings[id]
                    if (record != null && item != null) renderTask(record, item)
                }
            }
        }
    }

    private fun statusText(record: SyncRecord): String {
        return getString(
            when {
                record.status == SyncStatus.ERROR && record.detail == "ambiguous_unicode_name" ->
                    R.string.sync_status_filename_collision
                record.status == SyncStatus.PAUSED && record.detail == "recovery_required" ->
                    R.string.sync_status_recovery_required
                record.status == SyncStatus.PAUSED && record.detail == "plan_changed" ->
                    R.string.sync_status_plan_changed
                record.detail == "mobile_data" &&
                    (record.status == SyncStatus.IDLE || record.status == SyncStatus.PAUSED) ->
                    R.string.sync_status_mobile_data
                !record.task.enabled && record.status == SyncStatus.PAUSED ->
                    R.string.sync_status_schedule_off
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
        )
    }

    private fun statusIcon(record: SyncRecord): Int = when {
        needsAttention(record) -> R.drawable.sync_status_attention_24
        else -> when (record.status) {
            SyncStatus.ERROR -> R.drawable.sync_status_error_24
            SyncStatus.CONFLICT, SyncStatus.DELETION_REVIEW -> R.drawable.sync_status_attention_24
            SyncStatus.SCANNING, SyncStatus.SYNCING -> R.drawable.sync_status_running_24
            SyncStatus.COMPLETE -> R.drawable.sync_status_success_24
            SyncStatus.IDLE, SyncStatus.PAUSED -> R.drawable.sync_status_idle_24
        }
    }

    private fun statusColorAttribute(record: SyncRecord): Int = when {
        record.status == SyncStatus.ERROR -> androidx.appcompat.R.attr.colorError
        needsAttention(record) -> com.google.android.material.R.attr.colorSecondary
        record.status == SyncStatus.SCANNING || record.status == SyncStatus.SYNCING ->
            androidx.appcompat.R.attr.colorPrimary
        record.status == SyncStatus.COMPLETE -> com.google.android.material.R.attr.colorSecondary
        else -> com.google.android.material.R.attr.colorOnSurface
    }

    private fun displayPath(uriString: String): String = runCatching {
        Paths.get(URI(uriString)).toUserFriendlyString()
    }.getOrElse { getString(R.string.sync_folder_unavailable) }

    private fun intervalLabel(minutes: Int): String = SyncIntervals.label(requireContext(), minutes)

    private fun showGlobalScheduleAnchorChoices() {
        val currentAnchor = SyncManager.settings.value.scheduleAnchorMillis
        val choices = arrayOf(
            getString(R.string.sync_schedule_anchor_since_last_sync),
            getString(R.string.sync_schedule_anchor_set_date_time)
        )
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_schedule_anchor_title)
            .setSingleChoiceItems(choices, if (currentAnchor == null) 0 else 1) { dialog, which ->
                dialog.dismiss()
                if (which == 0) saveGlobalScheduleAnchor(null)
                else showScheduleAnchorPicker(currentAnchor, ::saveGlobalScheduleAnchor)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithLifecycle(viewLifecycleOwner)
    }

    private fun saveGlobalScheduleAnchor(anchorMillis: Long?) {
        if (!SyncManager.setScheduleAnchorMillis(anchorMillis)) {
            showToast(R.string.sync_global_setting_save_failed)
        }
    }

    private fun onBackgroundSettingChanged(enabled: Boolean) {
        if (!enabled) {
            applyBackgroundSetting(false)
            return
        }
        if (SyncManager.notificationsAllowed(requireContext())) {
            applyBackgroundSetting(true)
        } else {
            pendingBackgroundOptIn = true
            setBackgroundSwitch(false)
            requestNotificationsOrOpenSettings()
        }
    }

    private fun requestNotificationsOrOpenSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        showNotificationSettingsDialog()
    }

    private fun onNotificationPermissionResult(granted: Boolean) {
        if (!granted || !SyncManager.notificationsAllowed(requireContext())) {
            pendingBackgroundOptIn = false
            showNotificationSettingsDialog()
            return
        }
        if (pendingBackgroundOptIn) {
            pendingBackgroundOptIn = false
            applyBackgroundSetting(true)
        }
    }

    private fun applyBackgroundSetting(enabled: Boolean) {
        if (!SyncManager.setBackgroundEnabled(requireContext(), enabled)) {
            setBackgroundSwitch(false)
            showNotificationSettingsDialog()
            return
        }
        setBackgroundSwitch(enabled)
    }

    private fun setBackgroundSwitch(checked: Boolean) {
        isChangingBackgroundSetting = true
        binding.backgroundSwitch.isChecked = checked
        isChangingBackgroundSetting = false
    }

    private fun onBlockMobileTwoWaySettingChanged(blocked: Boolean) {
        binding.blockMobileTwoWaySwitch.isEnabled = false
        val previous = SyncManager.settings.value.blockMobileTwoWay
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { SyncManager.setBlockMobileTwoWay(blocked) }
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                if (view != null) {
                    setBlockMobileTwoWaySwitch(previous)
                    showToast(R.string.sync_global_setting_save_failed)
                }
            } finally {
                if (view != null) binding.blockMobileTwoWaySwitch.isEnabled = true
            }
        }
    }

    private fun setBlockMobileTwoWaySwitch(checked: Boolean) {
        isChangingMobileDataSetting = true
        binding.blockMobileTwoWaySwitch.isChecked = checked
        isChangingMobileDataSetting = false
    }

    private fun showBandwidthLimitDialog() {
        val inputLayout = TextInputLayout(requireContext()).apply {
            hint = getString(R.string.sync_bandwidth_limit_input_hint)
        }
        val input = TextInputEditText(inputLayout.context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
            setText(SyncManager.bandwidthLimitMbps.toString())
            setSelection(text?.length ?: 0)
        }
        inputLayout.addView(input)
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_bandwidth_limit_dialog_title)
            .setView(inputLayout)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val limit = input.text?.toString()?.toIntOrNull()
                if (limit == null || limit !in MIN_BANDWIDTH_LIMIT_MBPS..MAX_BANDWIDTH_LIMIT_MBPS) {
                    inputLayout.error = getString(R.string.sync_bandwidth_limit_invalid)
                    return@setOnClickListener
                }
                inputLayout.error = null
                dialog.dismiss()
                saveBandwidthLimit(limit)
            }
        }
        dialog.show()
    }

    private fun saveBandwidthLimit(limit: Int) {
        val previous = SyncManager.bandwidthLimitMbps
        binding.bandwidthLimitButton.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { SyncManager.setBandwidthLimitMbps(limit) }
                if (view != null) renderBandwidthLimit(limit)
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                if (view != null) {
                    renderBandwidthLimit(previous)
                    showToast(R.string.sync_global_setting_save_failed)
                }
            } finally {
                if (view != null) binding.bandwidthLimitButton.isEnabled = true
            }
        }
    }

    private fun renderBandwidthLimit(limit: Int) {
        binding.bandwidthLimitButton.text = getString(R.string.sync_bandwidth_limit_summary, limit)
    }

    private fun showNotificationSettingsDialog() {
        if (!isAdded) return
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_notification_required_title)
            .setMessage(R.string.sync_notification_required_message)
            .setPositiveButton(R.string.sync_open_settings) { _, _ -> openNotificationSettings() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openNotificationSettings() {
        val context = requireContext()
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null))
        }
        try {
            awaitingNotificationSettings = pendingBackgroundOptIn
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            openAppSettings()
        }
    }

    private fun openBatterySettings() = openAppSettings()

    private fun openAppSettings() {
        val context = requireContext()
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null))
        try {
            awaitingNotificationSettings = pendingBackgroundOptIn
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            awaitingNotificationSettings = false
            showToast(R.string.activity_not_found)
        }
    }

    companion object {
        private const val STATE_BACKGROUND_OPT_IN = "sync.pendingBackgroundOptIn"
        private const val STATE_AWAITING_NOTIFICATION_SETTINGS = "sync.awaitingNotificationSettings"
        private const val MIN_BANDWIDTH_LIMIT_MBPS = 0
        private const val MAX_BANDWIDTH_LIMIT_MBPS = 10_000
    }
}
