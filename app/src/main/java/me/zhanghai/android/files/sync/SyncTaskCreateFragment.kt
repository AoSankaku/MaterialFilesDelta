/*
 * Copyright (c) 2026 Material Files contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.sync

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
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
    private var leftPath: Path? = null
    private var rightPath: Path? = null
    private var pendingFolderSide: SyncSide? = null
    private var isSaving = false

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
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_LEFT_URI, leftPath?.toUri()?.toString())
        outState.putString(STATE_RIGHT_URI, rightPath?.toUri()?.toString())
        outState.putString(STATE_FOLDER_SIDE, pendingFolderSide?.name)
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
        binding.modeGroup.setOnCheckedChangeListener { _, checkedId ->
            binding.modeHelpText.setText(
                if (checkedId == R.id.twoWayRadio) R.string.sync_mode_two_way_help
                else R.string.sync_mode_one_way_help
            )
        }
        renderSelectedFolders()
        renderSaveState(saveViewModel.state.value)

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                saveViewModel.state.collect(::renderSaveState)
            }
        }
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
        val interval = INTERVAL_MINUTES[binding.intervalSpinner.selectedItemPosition
            .coerceIn(INTERVAL_MINUTES.indices)]
        saveViewModel.save(name, left, right, mode, interval, binding.logSwitch.isChecked)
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
        private val INTERVAL_MINUTES = listOf(15, 30, 60, 120, 360, 720, 1440, 0)
    }
}
