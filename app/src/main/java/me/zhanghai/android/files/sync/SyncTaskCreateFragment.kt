/*
 * Copyright (c) 2026 Material Files contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.sync

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java8.nio.file.Path
import java8.nio.file.Paths
import java.net.URI
import kotlinx.coroutines.launch
import me.zhanghai.android.files.R
import me.zhanghai.android.files.cryptomator.isCryptomatorPath
import me.zhanghai.android.files.databinding.SyncTaskCreateFragmentBinding
import me.zhanghai.android.files.filelist.FileListActivity
import me.zhanghai.android.files.filelist.name
import me.zhanghai.android.files.filelist.toUserFriendlyString
import me.zhanghai.android.files.util.hideSoftInput
import me.zhanghai.android.files.util.launchSafe
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.util.viewModels

class SyncTaskCreateFragment : Fragment() {
    private val saveViewModel by viewModels { { SyncTaskSaveViewModel() } }
    private lateinit var binding: SyncTaskCreateFragmentBinding
    private lateinit var intervalInputViews: SyncIntervalInputViews
    private var leftPath: Path? = null
    private var rightPath: Path? = null
    private var pendingFolderSide: SyncSide? = null
    private var isSaving = false
    private var scheduleAnchorOverride = false
    private var scheduleAnchorMillis: Long? = null
    private var globalScheduleAnchorMillis: Long? = SyncManager.settings.value.scheduleAnchorMillis

    private val openDirectoryLauncher = registerForActivityResult(
        FileListActivity.OpenDirectoryContract(), ::onFolderSelected
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        leftPath = savedInstanceState?.getString(STATE_LEFT_URI)?.let(::pathFromUri)
        rightPath = savedInstanceState?.getString(STATE_RIGHT_URI)?.let(::pathFromUri)
        pendingFolderSide = savedInstanceState?.getString(STATE_FOLDER_SIDE)?.let {
            runCatching { SyncSide.valueOf(it) }.getOrNull()
        }
        scheduleAnchorOverride =
            savedInstanceState?.getBoolean(STATE_SCHEDULE_ANCHOR_OVERRIDE) == true
        scheduleAnchorMillis = savedInstanceState
            ?.takeIf { it.containsKey(STATE_SCHEDULE_ANCHOR_MILLIS) }
            ?.getLong(STATE_SCHEDULE_ANCHOR_MILLIS)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_LEFT_URI, leftPath?.toUri()?.toString())
        outState.putString(STATE_RIGHT_URI, rightPath?.toUri()?.toString())
        outState.putString(STATE_FOLDER_SIDE, pendingFolderSide?.name)
        outState.putBoolean(STATE_SCHEDULE_ANCHOR_OVERRIDE, scheduleAnchorOverride)
        scheduleAnchorMillis?.let { outState.putLong(STATE_SCHEDULE_ANCHOR_MILLIS, it) }
        if (::binding.isInitialized) {
            outState.putInt(STATE_INTERVAL_POSITION, binding.intervalSpinner.selectedItemPosition)
            outState.putString(STATE_INTERVAL_HOURS,
                binding.intervalInputContainer.intervalHoursEdit.text?.toString())
            outState.putString(STATE_INTERVAL_MINUTES,
                binding.intervalInputContainer.intervalMinutesEdit.text?.toString())
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View = SyncTaskCreateFragmentBinding.inflate(inflater, container, false)
        .also { binding = it }.root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.root.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        (requireActivity() as AppCompatActivity).title = getString(R.string.sync_create_task_title)
        binding.leftPathButton.setOnClickListener { chooseFolder(SyncSide.LEFT) }
        binding.rightPathButton.setOnClickListener { chooseFolder(SyncSide.RIGHT) }
        binding.cancelFormButton.setOnClickListener { requireActivity().finish() }
        binding.saveTaskButton.setOnClickListener { saveTask() }
        binding.scheduleAnchorButton.setOnClickListener { showScheduleAnchorChoices() }
        intervalInputViews = SyncIntervalInputViews(binding.intervalInputContainer)
        binding.intervalSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?, view: View?, position: Int, id: Long
            ) {
                intervalInputViews.clearErrors()
                updateIntervalInputVisibility()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        binding.modeGroup.setOnCheckedChangeListener { _, checkedId ->
            binding.modeHelpText.setText(
                if (checkedId == R.id.twoWayRadio) R.string.sync_mode_two_way_help
                else R.string.sync_mode_one_way_help
            )
        }
        updateIntervalInputVisibility()
        renderScheduleAnchor()
        renderSelectedFolders()
        renderSaveState(saveViewModel.state.value)

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { saveViewModel.state.collect(::renderSaveState) }
                launch {
                    SyncManager.settings.collect {
                        globalScheduleAnchorMillis = it.scheduleAnchorMillis
                        renderScheduleAnchor()
                    }
                }
            }
        }
    }

    override fun onViewStateRestored(savedInstanceState: Bundle?) {
        super.onViewStateRestored(savedInstanceState)
        savedInstanceState ?: return
        val position = savedInstanceState.getInt(STATE_INTERVAL_POSITION, -1)
        if (position in SyncIntervals.PRESETS.indices.plus(SyncIntervals.CUSTOM_INDEX)) {
            binding.intervalSpinner.setSelection(position)
        }
        savedInstanceState.getString(STATE_INTERVAL_HOURS)?.let {
            binding.intervalInputContainer.intervalHoursEdit.setText(it)
        }
        savedInstanceState.getString(STATE_INTERVAL_MINUTES)?.let {
            binding.intervalInputContainer.intervalMinutesEdit.setText(it)
        }
        updateIntervalInputVisibility()
        renderScheduleAnchor()
    }

    private fun chooseFolder(side: SyncSide) {
        binding.taskNameEdit.hideSoftInput()
        binding.taskNameEdit.clearFocus()
        binding.root.requestFocus()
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
        if (isSaving) return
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
        val selectedPosition = binding.intervalSpinner.selectedItemPosition
        val interval = if (selectedPosition == SyncIntervals.CUSTOM_INDEX) {
            when (val input = intervalInputViews.parse()) {
                is SyncIntervalInput.Valid -> input.minutes
                is SyncIntervalInput.Error -> {
                    intervalInputViews.showError(input)
                    return
                }
            }
        } else {
            SyncIntervals.PRESETS.getOrNull(selectedPosition) ?: 15
        }
        saveViewModel.save(
            name, left, right, mode, interval, binding.logSwitch.isChecked,
            scheduleAnchorOverride, scheduleAnchorMillis
        )
    }

    private fun renderScheduleAnchor() {
        if (!::binding.isInitialized) return
        binding.scheduleAnchorButton.text = if (scheduleAnchorOverride) {
            scheduleAnchorLabel(requireContext(), scheduleAnchorMillis)
        } else {
            getString(
                R.string.sync_schedule_anchor_use_global,
                scheduleAnchorLabel(requireContext(), globalScheduleAnchorMillis)
            )
        }
    }

    private fun showScheduleAnchorChoices() {
        val globalLabel = scheduleAnchorLabel(requireContext(), globalScheduleAnchorMillis)
        val choices = arrayOf(
            getString(R.string.sync_schedule_anchor_use_global, globalLabel),
            getString(R.string.sync_schedule_anchor_since_last_sync),
            getString(R.string.sync_schedule_anchor_set_date_time)
        )
        val selected = when {
            !scheduleAnchorOverride -> 0
            scheduleAnchorMillis == null -> 1
            else -> 2
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_schedule_anchor_title)
            .setSingleChoiceItems(choices, selected) { dialog, which ->
                dialog.dismiss()
                when (which) {
                    0 -> {
                        scheduleAnchorOverride = false
                        scheduleAnchorMillis = null
                        renderScheduleAnchor()
                    }
                    1 -> {
                        scheduleAnchorOverride = true
                        scheduleAnchorMillis = null
                        renderScheduleAnchor()
                    }
                    else -> {
                        val currentAnchor = if (scheduleAnchorOverride) scheduleAnchorMillis
                        else globalScheduleAnchorMillis
                        showScheduleAnchorPicker(currentAnchor) { selectedMillis ->
                            scheduleAnchorOverride = true
                            scheduleAnchorMillis = selectedMillis
                            renderScheduleAnchor()
                        }
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithLifecycle(viewLifecycleOwner)
    }

    private fun updateIntervalInputVisibility() {
        if (!::intervalInputViews.isInitialized) return
        val isCustom = binding.intervalSpinner.selectedItemPosition == SyncIntervals.CUSTOM_INDEX
        intervalInputViews.setVisible(isCustom)
        intervalInputViews.setEnabled(isCustom && !isSaving)
    }

    private fun renderSaveState(state: SyncTaskSaveViewModel.State) {
        isSaving = state == SyncTaskSaveViewModel.State.Saving
        binding.saveTaskButton.isEnabled = !isSaving
        binding.cancelFormButton.isEnabled = !isSaving
        binding.leftPathButton.isEnabled = !isSaving
        binding.rightPathButton.isEnabled = !isSaving
        binding.taskNameEdit.isEnabled = !isSaving
        binding.modeGroup.isEnabled = !isSaving
        binding.oneWayRadio.isEnabled = !isSaving
        binding.twoWayRadio.isEnabled = !isSaving
        binding.intervalSpinner.isEnabled = !isSaving
        binding.scheduleAnchorButton.isEnabled = !isSaving
        updateIntervalInputVisibility()
        binding.logSwitch.isEnabled = !isSaving
        when (state) {
            SyncTaskSaveViewModel.State.Saved -> {
                showToast(R.string.sync_task_added)
                requireActivity().finish()
                saveViewModel.consumeResult()
            }
            SyncTaskSaveViewModel.State.Error -> {
                showToast(R.string.sync_task_save_failed)
                saveViewModel.consumeResult()
            }
            else -> Unit
        }
    }

    private fun pathFromUri(uri: String): Path? = runCatching { Paths.get(URI(uri)) }.getOrNull()

    companion object {
        private const val STATE_LEFT_URI = "sync.leftUri"
        private const val STATE_RIGHT_URI = "sync.rightUri"
        private const val STATE_FOLDER_SIDE = "sync.pendingFolderSide"
        private const val STATE_INTERVAL_POSITION = "sync.intervalPosition"
        private const val STATE_INTERVAL_HOURS = "sync.intervalHours"
        private const val STATE_INTERVAL_MINUTES = "sync.intervalMinutes"
        private const val STATE_SCHEDULE_ANCHOR_OVERRIDE = "sync.scheduleAnchorOverride"
        private const val STATE_SCHEDULE_ANCHOR_MILLIS = "sync.scheduleAnchorMillis"
    }
}
