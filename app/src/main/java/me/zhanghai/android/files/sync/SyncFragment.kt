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
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java8.nio.file.Path
import java8.nio.file.Paths
import java.net.URI
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.cryptomator.isCryptomatorPath
import me.zhanghai.android.files.databinding.SyncFragmentBinding
import me.zhanghai.android.files.databinding.SyncTaskItemBinding
import me.zhanghai.android.files.filelist.FileListActivity
import me.zhanghai.android.files.filelist.name
import me.zhanghai.android.files.filelist.toUserFriendlyString
import me.zhanghai.android.files.util.launchSafe
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.util.viewModels
import java.text.DateFormat as JavaDateFormat

class SyncFragment : Fragment() {
    private val saveViewModel by viewModels { { SyncTaskSaveViewModel() } }
    private lateinit var binding: SyncFragmentBinding
    private val taskBindings = mutableMapOf<String, SyncTaskItemBinding>()
    private var leftPath: Path? = null
    private var rightPath: Path? = null
    private var pendingFolderSide: SyncSide? = null
    private var pendingBackgroundOptIn = false
    private var pendingManualTaskId: String? = null
    private var pendingApprovedFingerprint: String? = null
    private var awaitingNotificationSettings = false
    private var isSavingTask = false
    private var isChangingBackgroundSetting = false
    private var isChangingMobileDataSetting = false

    private val openDirectoryLauncher = registerForActivityResult(
        FileListActivity.OpenDirectoryContract(), ::onFolderSelected
    )
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(), ::onNotificationPermissionResult
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        leftPath = savedInstanceState?.getString(STATE_LEFT_URI)?.let(::pathFromUri)
        rightPath = savedInstanceState?.getString(STATE_RIGHT_URI)?.let(::pathFromUri)
        pendingFolderSide = savedInstanceState?.getString(STATE_FOLDER_SIDE)?.let {
            runCatching { SyncSide.valueOf(it) }.getOrNull()
        }
        pendingBackgroundOptIn = savedInstanceState?.getBoolean(STATE_BACKGROUND_OPT_IN) == true
        pendingManualTaskId = savedInstanceState?.getString(STATE_MANUAL_TASK_ID)
        pendingApprovedFingerprint = savedInstanceState?.getString(STATE_APPROVED_FINGERPRINT)
        awaitingNotificationSettings = savedInstanceState?.getBoolean(STATE_AWAITING_NOTIFICATION_SETTINGS) == true
        formVisible = savedInstanceState?.getBoolean(STATE_FORM_VISIBLE) == true
    }

    private var formVisible = false

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_LEFT_URI, leftPath?.toUri()?.toString())
        outState.putString(STATE_RIGHT_URI, rightPath?.toUri()?.toString())
        outState.putString(STATE_FOLDER_SIDE, pendingFolderSide?.name)
        outState.putBoolean(STATE_BACKGROUND_OPT_IN, pendingBackgroundOptIn)
        outState.putString(STATE_MANUAL_TASK_ID, pendingManualTaskId)
        outState.putString(STATE_APPROVED_FINGERPRINT, pendingApprovedFingerprint)
        outState.putBoolean(STATE_AWAITING_NOTIFICATION_SETTINGS, awaitingNotificationSettings)
        outState.putBoolean(STATE_FORM_VISIBLE, formVisible)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = SyncFragmentBinding.inflate(inflater, container, false)
        .also { binding = it }
        .root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val activity = requireActivity() as AppCompatActivity
        activity.setSupportActionBar(binding.toolbar)
        activity.supportActionBar!!.setDisplayHomeAsUpEnabled(true)
        activity.title = getString(R.string.sync_title)

        binding.addTaskButton.setOnClickListener { showTaskForm(true) }
        binding.cancelFormButton.setOnClickListener { showTaskForm(false) }
        binding.leftPathButton.setOnClickListener { chooseFolder(SyncSide.LEFT) }
        binding.rightPathButton.setOnClickListener { chooseFolder(SyncSide.RIGHT) }
        binding.saveTaskButton.setOnClickListener { saveTask() }
        binding.modeGroup.setOnCheckedChangeListener { _, checkedId ->
            binding.modeHelpText.setText(
                if (checkedId == R.id.twoWayRadio) R.string.sync_mode_two_way_help
                else R.string.sync_mode_one_way_help
            )
        }
        binding.backgroundSwitch.setOnCheckedChangeListener { _, checked ->
            if (!isChangingBackgroundSetting) onBackgroundSettingChanged(checked)
        }
        binding.blockMobileTwoWaySwitch.setOnCheckedChangeListener { _, checked ->
            if (!isChangingMobileDataSetting) onBlockMobileTwoWaySettingChanged(checked)
        }
        binding.bandwidthLimitButton.setOnClickListener { showBandwidthLimitDialog() }
        binding.backgroundHelpText.setText(
            if (SyncManager.backgroundEnabled && !SyncManager.notificationsAllowed(requireContext()))
                R.string.sync_notification_block_background else R.string.sync_background_help
        )
        binding.notificationSettingsButton.setOnClickListener { openNotificationSettings() }
        binding.batterySettingsButton.setOnClickListener { openBatterySettings() }
        setBlockMobileTwoWaySwitch(SyncManager.blockMobileTwoWay)
        renderBandwidthLimit(SyncManager.bandwidthLimitMbps)
        showTaskForm(formVisible)
        renderSelectedFolders()
        renderSaveState(saveViewModel.state.value)

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { SyncManager.records.collect(::renderTasks) }
                launch { saveViewModel.state.collect(::renderSaveState) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (view == null) return
        SyncManager.refresh()
        SyncManager.reschedule(requireContext())
        setBackgroundSwitch(SyncManager.backgroundEnabled)
        setBlockMobileTwoWaySwitch(SyncManager.blockMobileTwoWay)
        renderBandwidthLimit(SyncManager.bandwidthLimitMbps)
        binding.backgroundHelpText.setText(
            if (SyncManager.backgroundEnabled && !SyncManager.notificationsAllowed(requireContext()))
                R.string.sync_notification_block_background else R.string.sync_background_help
        )
        if (awaitingNotificationSettings) {
            awaitingNotificationSettings = false
            if (SyncManager.notificationsAllowed(requireContext())) {
                val enableBackground = pendingBackgroundOptIn
                val manualTaskId = pendingManualTaskId
                val approvedFingerprint = pendingApprovedFingerprint
                pendingBackgroundOptIn = false
                pendingManualTaskId = null
                pendingApprovedFingerprint = null
                if (enableBackground) applyBackgroundSetting(true)
                manualTaskId?.let { startManualSync(it, approvedFingerprint) }
            } else {
                pendingBackgroundOptIn = false
                pendingManualTaskId = null
                pendingApprovedFingerprint = null
            }
        }
    }

    override fun onDestroyView() {
        taskBindings.clear()
        super.onDestroyView()
    }

    private fun showTaskForm(show: Boolean) {
        formVisible = show
        binding.taskFormCard.isVisible = show
        binding.addTaskButton.isVisible = !show
        if (show) {
            binding.taskNameLayout.error = null
            binding.taskNameEdit.requestFocus()
        } else if (!isSavingTask) {
            clearTaskForm()
        }
    }

    private fun clearTaskForm() {
        leftPath = null
        rightPath = null
        binding.taskNameEdit.setText("")
        binding.oneWayRadio.isChecked = true
        binding.intervalSpinner.setSelection(0)
        binding.logSwitch.isChecked = true
        renderSelectedFolders()
    }

    private fun chooseFolder(side: SyncSide) {
        pendingFolderSide = side
        val initialPath = if (side == SyncSide.LEFT) leftPath else rightPath
        openDirectoryLauncher.launchSafe(initialPath, this)
    }

    private fun onFolderSelected(path: Path?) {
        val side = pendingFolderSide
        pendingFolderSide = null
        path ?: return
        if (path.isCryptomatorPath) {
            showToast(R.string.sync_unsupported_vault)
            return
        }
        when (side) {
            SyncSide.LEFT -> leftPath = path
            SyncSide.RIGHT -> rightPath = path
            null -> return
        }
        renderSelectedFolders()
    }

    private fun renderSelectedFolders() {
        binding.leftPathText.text = leftPath?.toUserFriendlyString()
            ?: getString(R.string.sync_folder_not_selected)
        binding.rightPathText.text = rightPath?.toUserFriendlyString()
            ?: getString(R.string.sync_folder_not_selected)
    }

    private fun saveTask() {
        if (isSavingTask) return
        val left = leftPath
        val right = rightPath
        if (left == null || right == null) {
            showToast(R.string.sync_select_both_folders)
            return
        }
        if (left.toAbsolutePath().normalize().toUri() == right.toAbsolutePath().normalize().toUri()) {
            showToast(R.string.sync_same_folder)
            return
        }
        val name = binding.taskNameEdit.text?.toString().orEmpty().trim().ifBlank {
            getString(R.string.sync_default_task_name, left.name, right.name)
        }
        val mode = if (binding.twoWayRadio.isChecked) SyncMode.TWO_WAY else SyncMode.ONE_WAY
        val interval = INTERVAL_MINUTES[binding.intervalSpinner.selectedItemPosition
            .coerceIn(INTERVAL_MINUTES.indices)]
        saveViewModel.save(name, left, right, mode, interval, binding.logSwitch.isChecked)
    }

    private fun renderSaveState(state: SyncTaskSaveViewModel.State) {
        isSavingTask = state == SyncTaskSaveViewModel.State.Saving
        binding.saveTaskButton.isEnabled = !isSavingTask
        binding.leftPathButton.isEnabled = !isSavingTask
        binding.rightPathButton.isEnabled = !isSavingTask
        binding.taskNameEdit.isEnabled = !isSavingTask
        binding.modeGroup.isEnabled = !isSavingTask
        binding.intervalSpinner.isEnabled = !isSavingTask
        binding.logSwitch.isEnabled = !isSavingTask
        when (state) {
            SyncTaskSaveViewModel.State.Saved -> {
                showToast(R.string.sync_task_added)
                showTaskForm(false)
                saveViewModel.consumeResult()
            }
            SyncTaskSaveViewModel.State.Error -> {
                showToast(R.string.sync_task_save_failed)
                saveViewModel.consumeResult()
            }
            else -> Unit
        }
    }

    private fun renderTasks(records: List<SyncRecord>) {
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

    private fun renderTask(record: SyncRecord, item: SyncTaskItemBinding) {
        val task = record.task
        item.taskNameText.text = task.name.ifBlank { getString(R.string.sync_title) }
        item.pathsText.text = getString(
            R.string.sync_task_paths,
            displayPath(task.leftUri), displayPath(task.rightUri)
        )
        item.modeText.text = getString(
            if (task.mode == SyncMode.ONE_WAY) R.string.sync_task_mode_interval_one_way
            else R.string.sync_task_mode_interval_two_way,
            intervalLabel(task.intervalMinutes)
        )
        item.enabledSwitch.setOnCheckedChangeListener(null)
        item.enabledSwitch.isChecked = task.enabled
        item.enabledSwitch.setOnCheckedChangeListener { _, isChecked ->
            SyncManager.setTaskEnabled(task.id, isChecked)
        }
        item.loggingSwitch.setOnCheckedChangeListener(null)
        item.loggingSwitch.isChecked = task.logEnabled
        item.loggingSwitch.setOnCheckedChangeListener { _, isChecked ->
            SyncManager.setLogging(task.id, isChecked)
        }
        item.statusText.text = statusText(record)
        item.statusText.contentDescription = getString(
            R.string.sync_task_status_content_description, item.statusText.text
        )
        val hasProgress = record.status == SyncStatus.SCANNING || record.status == SyncStatus.SYNCING
        item.progress.isVisible = hasProgress
        item.progressText.isVisible = hasProgress && record.total > 0
        if (hasProgress) {
            item.progress.isIndeterminate = record.total <= 0
            if (record.total > 0) {
                item.progress.max = PROGRESS_MAX
                item.progress.progress = (record.completed.toLong() * PROGRESS_MAX / record.total)
                    .toInt().coerceIn(0, PROGRESS_MAX)
                item.progressText.text = getString(
                    R.string.sync_progress_with_bytes,
                    getString(R.string.sync_progress_counts, record.completed, record.total),
                    android.text.format.Formatter.formatFileSize(requireContext(), record.bytes),
                    android.text.format.Formatter.formatFileSize(requireContext(), record.totalBytes)
                )
            } else {
                item.progressText.text = getString(R.string.sync_progress_scanning)
            }
        }
        item.lastRunText.text = if (record.lastRunMillis == 0L) {
            getString(R.string.sync_last_run_never)
        } else {
            getString(
                R.string.sync_last_run,
                DateFormat.getDateFormat(requireContext()).format(Date(record.lastRunMillis)) + " " +
                    DateFormat.getTimeFormat(requireContext()).format(Date(record.lastRunMillis))
            )
        }
        item.statusText.isVisible = true
        item.statusText.setTextColor(item.statusText.currentTextColor)
        val detailHelp = when (record.status) {
            SyncStatus.CONFLICT, SyncStatus.DELETION_REVIEW -> null
            SyncStatus.IDLE -> detailHelpMessage(record.detail)
            SyncStatus.PAUSED, SyncStatus.ERROR -> detailHelpMessage(record.detail)
            else -> null
        }
        if (detailHelp != null) {
            item.statusText.append("\n")
            item.statusText.append(getString(detailHelp))
        }
        val isRunning = record.status == SyncStatus.SCANNING || record.status == SyncStatus.SYNCING
        val isPaused = record.status == SyncStatus.PAUSED
        item.pauseButton.isVisible = isRunning || (isPaused && task.enabled)
        item.pauseButton.setText(if (isPaused) R.string.sync_resume else R.string.sync_pause)
        item.pauseButton.setOnClickListener {
            if (isPaused) onStartNow(record.task.id) else SyncManager.pause(record.task.id)
        }
        item.syncNowButton.setText(when (record.status) {
            SyncStatus.DELETION_REVIEW -> R.string.sync_review_deletions
            SyncStatus.CONFLICT -> R.string.sync_review_conflicts
            else -> R.string.sync_now
        })
        item.syncNowButton.isEnabled = !isRunning
        item.syncNowButton.setOnClickListener { onStartNow(record.task.id) }
        item.removeButton.setOnClickListener { confirmRemoveTask(record.task.id) }
        item.logsButton.setOnClickListener { showLogs(record.task.id) }
    }

    private fun statusText(record: SyncRecord): String = getString(
        if (record.detail == "mobile_data" &&
            (record.status == SyncStatus.IDLE || record.status == SyncStatus.PAUSED))
            R.string.sync_status_mobile_data
        else if (!record.task.enabled && record.status == SyncStatus.PAUSED) R.string.sync_status_schedule_off
        else when (record.status) {
            SyncStatus.IDLE -> R.string.sync_status_idle
            SyncStatus.SCANNING -> R.string.sync_status_scanning
            SyncStatus.SYNCING -> R.string.sync_status_syncing
            SyncStatus.COMPLETE -> R.string.sync_status_complete
            SyncStatus.PAUSED -> R.string.sync_status_paused
            SyncStatus.CONFLICT -> R.string.sync_status_conflict
            SyncStatus.DELETION_REVIEW -> R.string.sync_status_deletion_review
            SyncStatus.ERROR -> R.string.sync_status_error
        }
    )

    private fun detailHelpMessage(detail: String): Int? = when (detail) {
        "mobile_data" -> R.string.sync_mobile_data_help
        "recovery_required" -> R.string.sync_recovery_help
        "plan_changed" -> R.string.sync_plan_changed_help
        "interrupted", "cancelled" -> R.string.sync_interrupted_help
        "io_error", "callback_error" -> R.string.sync_error_help
        else -> null
    }

    private fun displayPath(uriString: String): String = runCatching {
        Paths.get(URI(uriString)).toUserFriendlyString()
    }.getOrElse { getString(R.string.sync_folder_unavailable) }

    private fun intervalLabel(minutes: Int): String = when (minutes) {
        15 -> getString(R.string.sync_interval_15_minutes)
        30 -> getString(R.string.sync_interval_30_minutes)
        60 -> getString(R.string.sync_interval_1_hour)
        120 -> getString(R.string.sync_interval_2_hours)
        360 -> getString(R.string.sync_interval_6_hours)
        720 -> getString(R.string.sync_interval_12_hours)
        1440 -> getString(R.string.sync_interval_24_hours)
        else -> getString(R.string.sync_interval_15_minutes)
    }

    private fun onStartNow(id: String) {
        val record = SyncManager.records.value.firstOrNull { it.task.id == id } ?: return
        when (record.status) {
            SyncStatus.DELETION_REVIEW -> showDeletionReview(record)
            SyncStatus.CONFLICT -> showConflictReview(record)
            else -> startManualSync(id)
        }
    }

    private fun startManualSync(id: String, approvedFingerprint: String? = null) {
        if (approvedFingerprint != null) {
            val current = SyncManager.records.value.firstOrNull { it.task.id == id }
            if (current?.status != SyncStatus.DELETION_REVIEW ||
                current.pendingPlanFingerprint != approvedFingerprint) {
                showToast(R.string.sync_stale_plan)
                return
            }
        }
        if (!SyncManager.notificationsAllowed(requireContext())) {
            pendingManualTaskId = id
            pendingApprovedFingerprint = approvedFingerprint
            requestNotificationsOrOpenSettings(backgroundOptIn = false)
            return
        }
        try {
            SyncManager.startNow(requireContext(), id, approvedFingerprint)
        } catch (_: Exception) {
            showToast(R.string.sync_start_failed)
        }
    }

    private fun showDeletionReview(record: SyncRecord) {
        val fingerprint = record.pendingPlanFingerprint ?: run {
            showToast(R.string.sync_stale_plan)
            return
        }
        val displayedDeletes = record.pendingDeletes.toList()
        if (displayedDeletes.isEmpty()) {
            showToast(R.string.sync_no_pending_deletions)
            return
        }
        val pathsView = createScrollablePaths(displayedDeletes.map(::displayDeletionPath))
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_deletion_title)
            .setMessage(R.string.sync_deletion_message)
            .setView(pathsView)
            .setPositiveButton(R.string.sync_approve_deletions, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val current = SyncManager.records.value.firstOrNull { it.task.id == record.task.id }
                if (current?.status != SyncStatus.DELETION_REVIEW ||
                    current.pendingPlanFingerprint != fingerprint || current.pendingDeletes != displayedDeletes) {
                    dialog.dismiss()
                    showToast(R.string.sync_stale_plan)
                    return@setOnClickListener
                }
                dialog.dismiss()
                try {
                    startManualSync(record.task.id, fingerprint)
                } catch (_: Exception) {
                    showToast(R.string.sync_stale_plan)
                }
            }
        }
        dialog.show()
    }

    private fun showConflictReview(record: SyncRecord) {
        val displayedConflicts = record.conflicts.toList()
        if (displayedConflicts.isEmpty()) {
            showToast(R.string.sync_stale_conflicts)
            return
        }
        val pathsView = createScrollablePaths(displayedConflicts)
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_conflict_title)
            .setMessage(R.string.sync_conflict_message)
            .setView(pathsView)
            .setPositiveButton(R.string.sync_retry_after_conflicts, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val current = SyncManager.records.value.firstOrNull { it.task.id == record.task.id }
                if (current?.status != SyncStatus.CONFLICT || current.conflicts != displayedConflicts) {
                    dialog.dismiss()
                    showToast(R.string.sync_stale_conflicts)
                    return@setOnClickListener
                }
                dialog.dismiss()
                startManualSync(record.task.id)
            }
        }
        dialog.show()
    }

    private fun createScrollablePaths(paths: List<String>): ScrollView = ScrollView(requireContext()).apply {
        isFillViewport = true
        val textView = TextView(context).apply {
            text = paths.joinToString("\n")
            setTextIsSelectable(true)
            setPadding(24, 8, 24, 8)
        }
        addView(textView, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            (resources.displayMetrics.density * 280).toInt()
        )
    }

    private fun displayDeletionPath(value: String): String {
        val separatorIndex = value.indexOf(": ")
        if (separatorIndex < 0) return value
        val side = when (value.substring(0, separatorIndex)) {
            "LEFT" -> getString(R.string.sync_side_left)
            "RIGHT" -> getString(R.string.sync_side_right)
            else -> return value
        }
        return getString(R.string.sync_deletion_path, side, value.substring(separatorIndex + 2))
    }

    private fun confirmRemoveTask(id: String) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_task_remove_title)
            .setMessage(R.string.sync_task_remove_message)
            .setPositiveButton(R.string.sync_remove_task) { _, _ -> SyncManager.deleteTask(id) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showLogs(id: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            val logs = withContext(Dispatchers.IO) { runCatching { SyncManager.logs(id) }.getOrDefault(emptyList()) }
            if (!isAdded) return@launch
            val text = if (logs.isEmpty()) getString(R.string.sync_logs_empty) else logs
                .asReversed()
                .joinToString("\n\n") { log ->
                    val time = JavaDateFormat.getDateTimeInstance().format(Date(log.timeMillis))
                    val event = getString(logEventMessage(log.event))
                    val detail = log.relativePath.takeIf(String::isNotBlank)?.let { "\n$it" }.orEmpty()
                    getString(R.string.sync_log_entry, time, event) + detail
                }
            val content = TextView(requireContext()).apply {
                this.text = text
                setTextIsSelectable(true)
                setPadding(24, 12, 24, 12)
            }
            val scroll = ScrollView(requireContext()).apply {
                addView(content, ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (resources.displayMetrics.density * 420).toInt()
                )
            }
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.sync_logs_title)
                .setView(scroll)
                .setNeutralButton(R.string.sync_clear_logs, null)
                .setPositiveButton(android.R.string.ok, null)
                .create()
                .also { dialog ->
                    dialog.setOnShowListener {
                        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL)
                            .setOnClickListener { confirmClearLogs(id, dialog) }
                    }
                    dialog.show()
                }
        }
    }

    private fun confirmClearLogs(id: String, logsDialog: androidx.appcompat.app.AlertDialog) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_clear_logs_title)
            .setPositiveButton(R.string.sync_clear_logs) { _, _ ->
                SyncManager.clearLogs(id)
                logsDialog.dismiss()
                showLogs(id)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun logEventMessage(event: String): Int = when (event) {
        "STARTED" -> R.string.sync_log_run_started
        "COMPLETE" -> R.string.sync_log_run_complete
        "PAUSED", "INTERRUPTED" -> R.string.sync_log_run_paused
        "CONFLICT" -> R.string.sync_log_run_conflict
        "DELETION_REVIEW" -> R.string.sync_log_deletion_review
        "ERROR" -> R.string.sync_log_run_error
        "RECOVERY_REQUIRED" -> R.string.sync_log_recovery_required
        "MOBILE_DATA_BLOCKED" -> R.string.sync_log_mobile_data_blocked
        "COPY_LEFT", "COPY_RIGHT" -> R.string.sync_log_copy
        "CREATE_DIRECTORY_LEFT", "CREATE_DIRECTORY_RIGHT" -> R.string.sync_log_create_directory
        "DELETE_LEFT", "DELETE_RIGHT" -> R.string.sync_log_delete
        else -> R.string.sync_log_unknown
    }

    private fun onBackgroundSettingChanged(enabled: Boolean) {
        if (!enabled) {
            isChangingBackgroundSetting = true
            val applied = SyncManager.setBackgroundEnabled(requireContext(), false)
            binding.backgroundSwitch.isChecked = SyncManager.backgroundEnabled
            isChangingBackgroundSetting = false
            if (applied) showToast(R.string.sync_background_disabled)
            return
        }
        if (SyncManager.notificationsAllowed(requireContext())) {
            applyBackgroundSetting(true)
        } else {
            pendingBackgroundOptIn = true
            setBackgroundSwitch(false)
            requestNotificationsOrOpenSettings(backgroundOptIn = true)
        }
    }

    private fun requestNotificationsOrOpenSettings(backgroundOptIn: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            pendingBackgroundOptIn = backgroundOptIn
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        showNotificationSettingsDialog()
    }

    private fun onNotificationPermissionResult(granted: Boolean) {
        if (!granted || !SyncManager.notificationsAllowed(requireContext())) {
            pendingBackgroundOptIn = false
            pendingManualTaskId = null
            pendingApprovedFingerprint = null
            showNotificationSettingsDialog()
            return
        }
        val shouldEnableBackground = pendingBackgroundOptIn
        val taskId = pendingManualTaskId
        val approvedFingerprint = pendingApprovedFingerprint
        pendingBackgroundOptIn = false
        pendingManualTaskId = null
        pendingApprovedFingerprint = null
        if (shouldEnableBackground) applyBackgroundSetting(true)
        taskId?.let { startManualSync(it, approvedFingerprint) }
    }

    private fun applyBackgroundSetting(enabled: Boolean) {
        val applied = SyncManager.setBackgroundEnabled(requireContext(), enabled)
        if (!applied) {
            setBackgroundSwitch(false)
            showNotificationSettingsDialog()
            return
        }
        setBackgroundSwitch(enabled)
        showToast(if (enabled) R.string.sync_background_enabled else R.string.sync_background_disabled)
    }

    private fun setBackgroundSwitch(checked: Boolean) {
        isChangingBackgroundSetting = true
        binding.backgroundSwitch.isChecked = checked
        isChangingBackgroundSetting = false
    }

    private fun onBlockMobileTwoWaySettingChanged(enabled: Boolean) {
        binding.blockMobileTwoWaySwitch.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { SyncManager.setBlockMobileTwoWay(enabled) }
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                if (view != null) {
                    setBlockMobileTwoWaySwitch(!enabled)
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
        val previousLimit = SyncManager.bandwidthLimitMbps
        binding.bandwidthLimitButton.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { SyncManager.setBandwidthLimitMbps(limit) }
                if (view != null) renderBandwidthLimit(limit)
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                if (view != null) {
                    renderBandwidthLimit(previousLimit)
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
            awaitingNotificationSettings = pendingBackgroundOptIn || pendingManualTaskId != null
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
            awaitingNotificationSettings = pendingBackgroundOptIn || pendingManualTaskId != null
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            awaitingNotificationSettings = false
            showToast(R.string.activity_not_found)
        }
    }

    private fun pathFromUri(uri: String): Path? = runCatching { Paths.get(URI(uri)) }.getOrNull()

    companion object {
        private const val STATE_LEFT_URI = "sync.leftUri"
        private const val STATE_RIGHT_URI = "sync.rightUri"
        private const val STATE_FOLDER_SIDE = "sync.pendingFolderSide"
        private const val STATE_BACKGROUND_OPT_IN = "sync.pendingBackgroundOptIn"
        private const val STATE_MANUAL_TASK_ID = "sync.pendingManualTaskId"
        private const val STATE_APPROVED_FINGERPRINT = "sync.pendingApprovedFingerprint"
        private const val STATE_AWAITING_NOTIFICATION_SETTINGS = "sync.awaitingNotificationSettings"
        private const val STATE_FORM_VISIBLE = "sync.formVisible"
        private const val PROGRESS_MAX = 1000
        private const val MIN_BANDWIDTH_LIMIT_MBPS = 0
        private const val MAX_BANDWIDTH_LIMIT_MBPS = 10_000
        private val INTERVAL_MINUTES = listOf(15, 30, 60, 120, 360, 720, 1440)
    }
}
