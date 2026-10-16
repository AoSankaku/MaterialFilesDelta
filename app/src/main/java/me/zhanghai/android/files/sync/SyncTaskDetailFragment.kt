/*
 * Copyright (c) 2026 Material Files contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.sync

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.text.format.DateFormat
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java8.nio.file.Paths
import java.net.URI
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.databinding.SyncIntervalInputBinding
import me.zhanghai.android.files.databinding.SyncTaskDetailFragmentBinding
import me.zhanghai.android.files.filelist.toUserFriendlyString
import me.zhanghai.android.files.util.showToast

class SyncTaskDetailFragment : Fragment() {
    private lateinit var binding: SyncTaskDetailFragmentBinding
    private val taskId: String get() = requireArguments().getString(ARG_TASK_ID)!!
    private var record: SyncRecord? = null
    private var settings = SyncSettings()
    private var isChangingEnabled = false
    private var isChangingLogging = false
    private var isClearingComparisonCache = false
    private var hasPendingBackgroundOverride = false
    private var pendingBackgroundOverride: Boolean? = null
    private var pendingManualStart = false
    private var pendingApprovedFingerprint: String? = null
    private var awaitingNotificationSettings = false

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(), ::onNotificationPermissionResult
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hasPendingBackgroundOverride =
            savedInstanceState?.getBoolean(STATE_HAS_PENDING_BACKGROUND_OVERRIDE) == true
        pendingBackgroundOverride = when (savedInstanceState?.getInt(
            STATE_PENDING_BACKGROUND_OVERRIDE, PENDING_BACKGROUND_INHERIT
        )) {
            PENDING_BACKGROUND_ON -> true
            PENDING_BACKGROUND_OFF -> false
            else -> null
        }
        pendingManualStart = savedInstanceState?.getBoolean(STATE_PENDING_MANUAL_START) == true
        pendingApprovedFingerprint = savedInstanceState?.getString(STATE_APPROVED_FINGERPRINT)
        awaitingNotificationSettings =
            savedInstanceState?.getBoolean(STATE_AWAITING_NOTIFICATION_SETTINGS) == true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_HAS_PENDING_BACKGROUND_OVERRIDE, hasPendingBackgroundOverride)
        outState.putInt(STATE_PENDING_BACKGROUND_OVERRIDE, when (pendingBackgroundOverride) {
            true -> PENDING_BACKGROUND_ON
            false -> PENDING_BACKGROUND_OFF
            null -> PENDING_BACKGROUND_INHERIT
        })
        outState.putBoolean(STATE_PENDING_MANUAL_START, pendingManualStart)
        outState.putString(STATE_APPROVED_FINGERPRINT, pendingApprovedFingerprint)
        outState.putBoolean(STATE_AWAITING_NOTIFICATION_SETTINGS, awaitingNotificationSettings)
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View = SyncTaskDetailFragmentBinding.inflate(inflater, container, false)
        .also { binding = it }.root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        settings = SyncManager.settings.value
        binding.enabledSwitch.setOnCheckedChangeListener { _, enabled ->
            if (!isChangingEnabled) SyncManager.setTaskEnabled(taskId, enabled)
        }
        binding.loggingSwitch.setOnCheckedChangeListener { _, enabled ->
            if (!isChangingLogging) SyncManager.setLogging(taskId, enabled)
        }
        binding.intervalButton.setOnClickListener { showIntervalChoices() }
        binding.scheduleAnchorButton.setOnClickListener { showScheduleAnchorChoices() }
        binding.backgroundOverrideButton.setOnClickListener { showBackgroundOverrideChoices() }
        binding.mobileOverrideButton.setOnClickListener { showMobileOverrideChoices() }
        binding.syncNowButton.setOnClickListener { onStartNow() }
        binding.recoveryButton.setOnClickListener { openRecovery() }
        binding.pauseButton.setOnClickListener {
            val current = record ?: return@setOnClickListener
            if (current.status == SyncStatus.PAUSED) startManualSync()
            else SyncManager.pause(taskId)
        }
        binding.logsButton.setOnClickListener { showLogs() }
        binding.clearComparisonCacheButton.setOnClickListener { clearComparisonCache() }
        binding.removeButton.setOnClickListener { confirmRemoveTask() }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { SyncManager.records.collect(::renderRecords) }
                launch {
                    SyncManager.settings.collect {
                        settings = it
                        record?.let(::renderRecord)
                    }
                }
            }
        }
        renderRecords(SyncManager.records.value)
    }

    override fun onResume() {
        super.onResume()
        SyncManager.refresh()
        if (awaitingNotificationSettings) {
            awaitingNotificationSettings = false
            if (SyncManager.notificationsAllowed(requireContext())) {
                if (hasPendingBackgroundOverride) {
                    val value = pendingBackgroundOverride
                    clearPendingBackgroundOverride()
                    changeBackgroundOverride(value)
                }
                if (pendingManualStart) {
                    val fingerprint = pendingApprovedFingerprint
                    pendingManualStart = false
                    pendingApprovedFingerprint = null
                    startManualSync(fingerprint)
                }
            } else {
                clearPendingBackgroundOverride()
                pendingManualStart = false
                pendingApprovedFingerprint = null
            }
        }
    }

    private fun renderRecords(records: List<SyncRecord>) {
        record = records.firstOrNull { it.task.id == taskId }
        val current = record
        binding.detailContent.isVisible = current != null
        binding.missingText.isVisible = current == null
        if (current != null) renderRecord(current)
    }

    private fun renderRecord(current: SyncRecord) {
        val task = current.task
        (requireActivity() as AppCompatActivity).title =
            task.name.ifBlank { getString(R.string.sync_title) }
        val paths = getString(
            R.string.sync_task_paths, displayPath(task.leftUri), displayPath(task.rightUri)
        )
        // Replacing selectable text resets its selection and scrolls the focused view into sight.
        if (!TextUtils.equals(binding.pathsText.text, paths)) binding.pathsText.text = paths
        binding.modeText.text = getString(
            if (task.mode == SyncMode.ONE_WAY) R.string.sync_task_mode_interval_one_way
            else R.string.sync_task_mode_interval_two_way,
            intervalLabel(task.intervalMinutes)
        )
        binding.intervalButton.text = getString(
            R.string.sync_task_interval_summary, intervalLabel(task.intervalMinutes)
        )
        binding.scheduleAnchorButton.text = task.scheduleAnchorSummary(
            requireContext(), settings.scheduleAnchorMillis
        )
        binding.statusText.text = statusText(current)
        binding.statusText.contentDescription = getString(
            R.string.sync_task_status_content_description, binding.statusText.text
        )
        binding.statusIcon.setImageResource(statusIcon(current))
        binding.statusIcon.imageTintList = android.content.res.ColorStateList.valueOf(
            MaterialColors.getColor(binding.statusIcon, statusColorAttribute(current))
        )
        val help = detailHelpMessage(current.detail, current.status)
        binding.statusHelpText.isVisible = help != null
        if (help != null) binding.statusHelpText.setText(help)
        renderProgress(current)
        binding.lastRunText.text = if (current.lastRunMillis == 0L) {
            getString(R.string.sync_last_run_never)
        } else {
            getString(
                R.string.sync_last_run,
                DateFormat.getDateFormat(requireContext()).format(Date(current.lastRunMillis)) + " " +
                    DateFormat.getTimeFormat(requireContext()).format(Date(current.lastRunMillis))
            )
        }
        isChangingEnabled = true
        binding.enabledSwitch.isChecked = task.enabled
        isChangingEnabled = false
        isChangingLogging = true
        binding.loggingSwitch.isChecked = task.logEnabled
        isChangingLogging = false
        renderOverrides(task)

        val isRunning = current.status == SyncStatus.SCANNING || current.status == SyncStatus.SYNCING
        binding.pauseButton.isVisible = isRunning ||
            (current.status == SyncStatus.PAUSED && task.enabled)
        binding.pauseButton.setText(
            if (current.status == SyncStatus.PAUSED) R.string.sync_resume else R.string.sync_pause
        )
        binding.syncNowButton.setText(when {
            current.status == SyncStatus.PAUSED && current.detail == "recovery_required" ->
                R.string.sync_recovery_open
            current.status == SyncStatus.DELETION_REVIEW -> R.string.sync_review_deletions
            current.status == SyncStatus.CONFLICT -> R.string.sync_review_conflicts
            else -> R.string.sync_now
        })
        binding.recoveryButton.isVisible = current.status == SyncStatus.PAUSED &&
            current.detail == "recovery_required"
        if (current.status == SyncStatus.PAUSED && current.detail == "recovery_required") {
            binding.pauseButton.setText(R.string.sync_recovery_open)
        }
        binding.syncNowButton.isEnabled = !isRunning && !isClearingComparisonCache
        binding.pauseButton.isEnabled = !isClearingComparisonCache
        binding.clearComparisonCacheButton.isEnabled = !isRunning && !isClearingComparisonCache
        binding.clearComparisonCacheButton.setText(if (isClearingComparisonCache)
            R.string.sync_comparison_cache_clearing else R.string.sync_clear_comparison_cache)
    }

    private fun clearComparisonCache() {
        if (isClearingComparisonCache) return
        isClearingComparisonCache = true
        record?.let(::renderRecord)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val cleared = withContext(Dispatchers.IO) { SyncManager.clearComparisonCache(taskId) }
                if (view != null) showToast(if (cleared) R.string.sync_comparison_cache_cleared
                    else R.string.sync_comparison_cache_clear_failed)
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                if (view != null) showToast(R.string.sync_comparison_cache_clear_failed)
            } finally {
                isClearingComparisonCache = false
                if (view != null) record?.let(::renderRecord)
            }
        }
    }

    private fun renderProgress(current: SyncRecord) {
        val hasProgress = current.status == SyncStatus.SCANNING || current.status == SyncStatus.SYNCING
        binding.progress.isVisible = hasProgress
        binding.progressText.isVisible = hasProgress
        if (!hasProgress) return
        val progress = SyncProgressPresentation.from(requireContext(), current)
        binding.progress.isIndeterminate = progress.progress == null
        if (progress.progress != null) {
            binding.progress.max = SyncProgressPresentation.PROGRESS_MAX
            binding.progress.progress = progress.progress
        }
        binding.progressText.text = progress.text
    }

    private fun renderOverrides(task: SyncTask) {
        val backgroundValue = task.backgroundEnabledOverride?.let(::settingValue)
            ?: getString(
                R.string.sync_override_use_global,
                settingValue(settings.backgroundEnabled)
            )
        binding.backgroundOverrideButton.text =
            getString(R.string.sync_task_background_override_summary, backgroundValue)

        val allowsMobile = task.blockMobileTwoWayOverride?.not()
        val mobileValue = allowsMobile?.let(::settingValue)
            ?: getString(
                R.string.sync_override_use_global,
                settingValue(!settings.blockMobileTwoWay)
            )
        binding.mobileOverrideButton.text =
            getString(R.string.sync_task_mobile_override_summary, mobileValue)
        binding.mobileOverrideButton.isEnabled = task.mode == SyncMode.TWO_WAY
    }

    private fun settingValue(value: Boolean): String = getString(
        if (value) R.string.sync_override_value_on else R.string.sync_override_value_off
    )

    private fun showIntervalChoices() {
        val task = record?.task ?: return
        val selected = SyncIntervals.selectedPosition(task.intervalMinutes)
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_interval_title)
            .setSingleChoiceItems(R.array.sync_interval_entries, selected) { dialog, which ->
                dialog.dismiss()
                if (which == SyncIntervals.CUSTOM_INDEX) {
                    showCustomIntervalDialog(task.intervalMinutes)
                    return@setSingleChoiceItems
                }
                val minutes = SyncIntervals.PRESETS.getOrNull(which) ?: return@setSingleChoiceItems
                if (!SyncManager.setTaskIntervalMinutes(taskId, minutes)) {
                    showToast(R.string.sync_task_setting_save_failed)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithLifecycle(viewLifecycleOwner)
    }

    private fun showScheduleAnchorChoices() {
        val task = record?.task ?: return
        val globalLabel = scheduleAnchorLabel(requireContext(), settings.scheduleAnchorMillis)
        val choices = arrayOf(
            getString(R.string.sync_schedule_anchor_use_global, globalLabel),
            getString(R.string.sync_schedule_anchor_since_last_sync),
            getString(R.string.sync_schedule_anchor_set_date_time)
        )
        val selected = when {
            !task.scheduleAnchorOverride -> 0
            task.scheduleAnchorMillis == null -> 1
            else -> 2
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_schedule_anchor_title)
            .setSingleChoiceItems(choices, selected) { dialog, which ->
                dialog.dismiss()
                when (which) {
                    0 -> saveTaskScheduleAnchor(override = false, anchorMillis = null)
                    1 -> saveTaskScheduleAnchor(override = true, anchorMillis = null)
                    else -> showScheduleAnchorPicker(task.scheduleAnchor(settings.scheduleAnchorMillis)) {
                        saveTaskScheduleAnchor(override = true, anchorMillis = it)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithLifecycle(viewLifecycleOwner)
    }

    private fun saveTaskScheduleAnchor(override: Boolean, anchorMillis: Long?) {
        if (!SyncManager.setTaskScheduleAnchor(taskId, override, anchorMillis)) {
            showToast(R.string.sync_task_setting_save_failed)
        }
    }

    private fun showCustomIntervalDialog(currentMinutes: Int) {
        val inputBinding = SyncIntervalInputBinding.inflate(layoutInflater)
        val intervalInput = SyncIntervalInputViews(inputBinding)
        intervalInput.setMinutes(if (currentMinutes == 0) 15 else currentMinutes)
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_interval_custom_title)
            .setView(inputBinding.root)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                when (val input = intervalInput.parse()) {
                    is SyncIntervalInput.Valid -> {
                        if (!SyncManager.setTaskIntervalMinutes(taskId, input.minutes)) {
                            showToast(R.string.sync_task_setting_save_failed)
                        }
                        dialog.dismiss()
                    }
                    is SyncIntervalInput.Error -> intervalInput.showError(input)
                }
            }
        }
        dialog.showWithLifecycle(viewLifecycleOwner)
    }

    private fun showBackgroundOverrideChoices() {
        val current = record?.task ?: return
        val choices = arrayOf(
            getString(R.string.sync_override_use_global, settingValue(settings.backgroundEnabled)),
            getString(R.string.sync_override_value_on),
            getString(R.string.sync_override_value_off)
        )
        val selected = when (current.backgroundEnabledOverride) {
            null -> 0
            true -> 1
            false -> 2
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_override_choose_background)
            .setSingleChoiceItems(choices, selected) { dialog, which ->
                dialog.dismiss()
                when (which) {
                    0 -> changeBackgroundOverride(null)
                    1 -> changeBackgroundOverride(true)
                    2 -> changeBackgroundOverride(false)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithLifecycle(viewLifecycleOwner)
    }

    private fun changeBackgroundOverride(value: Boolean?) {
        val enabled = value ?: settings.backgroundEnabled
        if (enabled && !SyncManager.notificationsAllowed(requireContext())) {
            hasPendingBackgroundOverride = true
            pendingBackgroundOverride = value
            requestNotificationsOrShowSettings(backgroundOptIn = true)
            return
        }
        saveBackgroundOverride(value)
    }

    private fun saveBackgroundOverride(value: Boolean?) {
        binding.backgroundOverrideButton.isEnabled = false
        val context = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    SyncManager.setTaskBackgroundOverride(context, taskId, value)
                }
                if (!saved) {
                    if ((value ?: settings.backgroundEnabled) &&
                        !SyncManager.notificationsAllowed(requireContext())) {
                        hasPendingBackgroundOverride = true
                        pendingBackgroundOverride = value
                        requestNotificationsOrShowSettings(backgroundOptIn = true)
                    } else {
                        showToast(R.string.sync_task_setting_save_failed)
                    }
                }
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                showToast(R.string.sync_task_setting_save_failed)
            } finally {
                if (view != null) binding.backgroundOverrideButton.isEnabled = true
            }
        }
    }

    private fun showMobileOverrideChoices() {
        val current = record?.task ?: return
        val choices = arrayOf(
            getString(R.string.sync_override_use_global, settingValue(!settings.blockMobileTwoWay)),
            getString(R.string.sync_override_value_on),
            getString(R.string.sync_override_value_off)
        )
        val selected = when (current.blockMobileTwoWayOverride) {
            null -> 0
            false -> 1
            true -> 2
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_override_choose_mobile)
            .setSingleChoiceItems(choices, selected) { dialog, which ->
                dialog.dismiss()
                val blockedOverride = when (which) {
                    0 -> null
                    1 -> false
                    else -> true
                }
                if (!SyncManager.setTaskBlockMobileTwoWayOverride(taskId, blockedOverride)) {
                    showToast(R.string.sync_task_setting_save_failed)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithLifecycle(viewLifecycleOwner)
    }

    private fun onStartNow() {
        val current = record ?: return
        when (current.status) {
            SyncStatus.DELETION_REVIEW -> showDeletionReview(current)
            SyncStatus.CONFLICT -> showConflictReview(current)
            SyncStatus.PAUSED -> if (current.detail == "recovery_required") openRecovery() else startManualSync()
            else -> startManualSync()
        }
    }

    private fun openRecovery() {
        startActivity(SyncRecoveryActivity.createIntent(requireContext(), taskId))
    }

    private fun startManualSync(approvedFingerprint: String? = null) {
        val currentRecord = SyncManager.records.value.firstOrNull { it.task.id == taskId }
        if (currentRecord?.detail == "recovery_required") {
            openRecovery()
            return
        }
        if (approvedFingerprint != null) {
            val current = SyncManager.records.value.firstOrNull { it.task.id == taskId }
            if (current?.status != SyncStatus.DELETION_REVIEW ||
                current.pendingPlanFingerprint != approvedFingerprint) {
                showToast(R.string.sync_stale_plan)
                return
            }
        }
        if (!SyncManager.notificationsAllowed(requireContext())) {
            pendingManualStart = true
            pendingApprovedFingerprint = approvedFingerprint
            requestNotificationsOrShowSettings(backgroundOptIn = false)
            return
        }
        try {
            SyncManager.startNow(requireContext(), taskId, approvedFingerprint)
        } catch (_: Exception) {
            showToast(R.string.sync_start_failed)
        }
    }

    private fun showDeletionReview(current: SyncRecord) {
        val fingerprint = current.pendingPlanFingerprint ?: run {
            showToast(R.string.sync_stale_plan)
            return
        }
        val displayedDeletes = current.pendingDeletes.toList()
        if (displayedDeletes.isEmpty()) {
            showToast(R.string.sync_no_pending_deletions)
            return
        }
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_deletion_title)
            .setMessage(R.string.sync_deletion_message)
            .setView(createScrollablePaths(displayedDeletes.map(::displayDeletionPath)))
            .setPositiveButton(R.string.sync_approve_deletions, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val latest = SyncManager.records.value.firstOrNull { it.task.id == taskId }
                if (latest?.status != SyncStatus.DELETION_REVIEW ||
                    latest.pendingPlanFingerprint != fingerprint || latest.pendingDeletes != displayedDeletes) {
                    dialog.dismiss()
                    showToast(R.string.sync_stale_plan)
                    return@setOnClickListener
                }
                dialog.dismiss()
                startManualSync(fingerprint)
            }
        }
        dialog.showWithLifecycle(viewLifecycleOwner)
    }

    private fun showConflictReview(current: SyncRecord) {
        startActivity(SyncConflictActivity.createIntent(requireContext(), current.task.id))
    }

    private fun createScrollablePaths(paths: List<String>): ScrollView =
        ScrollView(requireContext()).apply {
            isFillViewport = true
            addView(TextView(context).apply {
                text = paths.joinToString("\n")
                setTextIsSelectable(true)
                setPadding(24, 8, 24, 8)
            }, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.density * 280).toInt()
            )
        }

    private fun displayDeletionPath(value: String): String {
        val separator = value.indexOf(": ")
        if (separator < 0) return value
        val side = when (value.substring(0, separator)) {
            "LEFT" -> getString(R.string.sync_side_left)
            "RIGHT" -> getString(R.string.sync_side_right)
            else -> return value
        }
        return getString(R.string.sync_deletion_path, side, value.substring(separator + 2))
    }

    private fun confirmRemoveTask() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_task_remove_title)
            .setMessage(R.string.sync_task_remove_message)
            .setPositiveButton(R.string.sync_remove_task) { _, _ ->
                try {
                    SyncManager.deleteTask(taskId)
                    requireActivity().finish()
                } catch (_: IllegalStateException) {
                    showToast(R.string.sync_recovery_task_remove_blocked)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithLifecycle(viewLifecycleOwner)
    }

    private fun showLogs() {
        viewLifecycleOwner.lifecycleScope.launch {
            val context = requireContext()
            val emptyText = context.getString(R.string.sync_logs_empty)
            val text = withContext(Dispatchers.IO) {
                SyncManager.flushLogs(taskId)
                val logs = runCatching { SyncManager.logs(taskId) }.getOrDefault(emptyList())
                if (logs.isEmpty()) emptyText else SyncLogFormatter.formatAll(context, logs)
            }
            if (!isAdded) return@launch
            val scroll = ScrollView(requireContext()).apply {
                addView(TextView(context).apply {
                    this.text = text
                    setTextIsSelectable(true)
                    setPadding(24, 12, 24, 12)
                }, ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.density * 420).toInt()
                )
            }
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.sync_logs_title)
                .setView(scroll)
                .setNegativeButton(R.string.sync_copy_logs, null)
                .setNeutralButton(R.string.sync_clear_logs, null)
                .setPositiveButton(android.R.string.ok, null)
                .create()
                .also { dialog ->
                    dialog.setOnShowListener {
                        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)
                            .setOnClickListener { copyLogs(text) }
                        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL)
                            .setOnClickListener { confirmClearLogs(dialog) }
                    }
                    dialog.showWithLifecycle(viewLifecycleOwner)
                }
        }
    }

    private fun confirmClearLogs(logsDialog: androidx.appcompat.app.AlertDialog) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_clear_logs_title)
            .setPositiveButton(R.string.sync_clear_logs) { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    withContext(Dispatchers.IO) { SyncManager.clearLogs(taskId) }
                    logsDialog.dismiss()
                    showLogs()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithLifecycle(viewLifecycleOwner)
    }

    private fun copyLogs(text: String) {
        val truncated = text.length > MAX_LOG_COPY_CHARACTERS
        val copiedText = if (truncated) {
            val notice = getString(R.string.sync_logs_copy_truncated)
            notice + "\n\n" + text.takeLast((MAX_LOG_COPY_CHARACTERS - notice.length - 2).coerceAtLeast(0))
        } else text
        requireContext().getSystemService(ClipboardManager::class.java).setPrimaryClip(
            ClipData.newPlainText(getString(R.string.sync_logs_title), copiedText)
        )
        showToast(if (truncated) R.string.sync_logs_copy_truncated else R.string.sync_logs_copied)
    }

    private fun requestNotificationsOrShowSettings(backgroundOptIn: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            showNotificationSettingsDialog(backgroundOptIn)
        }
    }

    private fun onNotificationPermissionResult(granted: Boolean) {
        if (!granted || !SyncManager.notificationsAllowed(requireContext())) {
            clearPendingBackgroundOverride()
            pendingManualStart = false
            pendingApprovedFingerprint = null
            showNotificationSettingsDialog(backgroundOptIn = false)
            return
        }
        if (hasPendingBackgroundOverride) {
            val value = pendingBackgroundOverride
            clearPendingBackgroundOverride()
            saveBackgroundOverride(value)
        }
        if (pendingManualStart) {
            val fingerprint = pendingApprovedFingerprint
            pendingManualStart = false
            pendingApprovedFingerprint = null
            startManualSync(fingerprint)
        }
    }

    private fun showNotificationSettingsDialog(backgroundOptIn: Boolean) {
        if (!isAdded) return
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_notification_required_title)
            .setMessage(R.string.sync_notification_required_message)
            .setPositiveButton(R.string.sync_open_settings) { _, _ ->
                openNotificationSettings(backgroundOptIn)
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                if (backgroundOptIn) clearPendingBackgroundOverride()
            }
            .showWithLifecycle(viewLifecycleOwner)
    }

    private fun openNotificationSettings(backgroundOptIn: Boolean) {
        val context = requireContext()
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null))
        }
        try {
            awaitingNotificationSettings = backgroundOptIn || pendingManualStart
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            openAppSettings(backgroundOptIn)
        }
    }

    private fun openAppSettings(backgroundOptIn: Boolean) {
        val context = requireContext()
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null))
        try {
            awaitingNotificationSettings = backgroundOptIn || pendingManualStart
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            awaitingNotificationSettings = false
            showToast(R.string.activity_not_found)
        }
    }

    private fun clearPendingBackgroundOverride() {
        hasPendingBackgroundOverride = false
        pendingBackgroundOverride = null
    }

    private fun statusText(current: SyncRecord): String = getString(
        when {
            current.status == SyncStatus.ERROR && current.detail == "ambiguous_unicode_name" ->
                R.string.sync_status_filename_collision
            current.status == SyncStatus.PAUSED && current.detail == "recovery_required" ->
                R.string.sync_status_recovery_required
            current.status == SyncStatus.PAUSED && current.detail == "plan_changed" ->
                R.string.sync_status_plan_changed
            current.detail == "mobile_data" &&
                (current.status == SyncStatus.IDLE || current.status == SyncStatus.PAUSED) ->
                R.string.sync_status_mobile_data
            !current.task.enabled && current.status == SyncStatus.PAUSED ->
                R.string.sync_status_schedule_off
            else -> when (current.status) {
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

    private fun needsAttention(current: SyncRecord): Boolean =
        current.status == SyncStatus.CONFLICT ||
            current.status == SyncStatus.DELETION_REVIEW ||
            (current.status == SyncStatus.PAUSED &&
                (current.detail == "recovery_required" || current.detail == "plan_changed"))

    private fun statusIcon(current: SyncRecord): Int = when {
        needsAttention(current) -> R.drawable.sync_status_attention_24
        else -> when (current.status) {
            SyncStatus.ERROR -> R.drawable.sync_status_error_24
            SyncStatus.CONFLICT, SyncStatus.DELETION_REVIEW -> R.drawable.sync_status_attention_24
            SyncStatus.SCANNING, SyncStatus.SYNCING -> R.drawable.sync_status_running_24
            SyncStatus.COMPLETE -> R.drawable.sync_status_success_24
            SyncStatus.IDLE, SyncStatus.PAUSED -> R.drawable.sync_status_idle_24
        }
    }

    private fun statusColorAttribute(current: SyncRecord): Int = when {
        current.status == SyncStatus.ERROR -> androidx.appcompat.R.attr.colorError
        needsAttention(current) -> com.google.android.material.R.attr.colorSecondary
        current.status == SyncStatus.SCANNING || current.status == SyncStatus.SYNCING ->
            androidx.appcompat.R.attr.colorPrimary
        current.status == SyncStatus.COMPLETE -> com.google.android.material.R.attr.colorSecondary
        else -> com.google.android.material.R.attr.colorOnSurface
    }

    private fun detailHelpMessage(detail: String, status: SyncStatus): Int? {
        if (detail == "resolution_stale") return R.string.sync_resolution_outdated
        if (status == SyncStatus.CONFLICT || status == SyncStatus.DELETION_REVIEW) return null
        return when (detail) {
            "ambiguous_unicode_name" -> R.string.sync_log_reason_ambiguous_unicode_name
            "mobile_data" -> R.string.sync_mobile_data_help
            "recovery_required" -> R.string.sync_recovery_help
            "plan_changed" -> R.string.sync_plan_changed_help
            "interrupted", "cancelled" -> R.string.sync_interrupted_help
            "io_error", "callback_error" -> R.string.sync_error_help
            else -> null
        }
    }

    private fun displayPath(uriString: String): String = runCatching {
        Paths.get(URI(uriString)).toUserFriendlyString()
    }.getOrElse { getString(R.string.sync_folder_unavailable) }

    private fun intervalLabel(minutes: Int): String = SyncIntervals.label(requireContext(), minutes)

    companion object {
        private const val MAX_LOG_COPY_CHARACTERS = 100_000
        private const val ARG_TASK_ID = "sync.taskId"
        private const val STATE_HAS_PENDING_BACKGROUND_OVERRIDE = "sync.pendingBackgroundOverrideSet"
        private const val STATE_PENDING_BACKGROUND_OVERRIDE = "sync.pendingBackgroundOverride"
        private const val STATE_PENDING_MANUAL_START = "sync.pendingManualStart"
        private const val STATE_APPROVED_FINGERPRINT = "sync.approvedFingerprint"
        private const val STATE_AWAITING_NOTIFICATION_SETTINGS = "sync.awaitingNotificationSettings"
        private const val PENDING_BACKGROUND_INHERIT = -1
        private const val PENDING_BACKGROUND_OFF = 0
        private const val PENDING_BACKGROUND_ON = 1

        fun newInstance(taskId: String) = SyncTaskDetailFragment().apply {
            arguments = Bundle().apply { putString(ARG_TASK_ID, taskId) }
        }
    }
}
