/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.net.URI
import java8.nio.file.Paths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.databinding.SyncConflictFragmentBinding
import me.zhanghai.android.files.filelist.toUserFriendlyString
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.util.startActivitySafe

class SyncConflictFragment : Fragment() {
    private var _binding: SyncConflictFragmentBinding? = null
    private val binding get() = _binding!!
    private val model by viewModels<SyncConflictViewModel>()
    private val taskId get() = requireArguments().getString(SyncTaskActivity.EXTRA_TASK_ID)!!
    private lateinit var adapter: SyncComparisonAdapter
    private var previewDialog: AlertDialog? = null
    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it && SyncManager.notificationsAllowed(requireContext())) startPending()
        else showToast(R.string.sync_notification_required_message)
    }
    private val settingsLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (SyncManager.notificationsAllowed(requireContext())) startPending()
        else showToast(R.string.sync_notification_required_message)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View =
        SyncConflictFragmentBinding.inflate(inflater, container, false).also { _binding = it }.root

    override fun onViewCreated(view: View, state: Bundle?) {
        adapter = SyncComparisonAdapter(
            onChoose = { path, side -> model.selection?.choose(path, side); model.changed() },
            onChooseFolder = { path, side -> model.selection?.chooseFolder(path, side); model.changed() },
            onMirror = { side -> model.selection?.setMirror(side); model.changed() },
            onExpand = { path ->
                if (!model.expandedFolders.add(path)) model.expandedFolders.remove(path)
                model.changed()
            },
            onOpen = ::openVersion,
            onInspect = { side, path -> model.inspect(taskId, requireContext(), side, path) }
        )
        binding.comparisonList.layoutManager = LinearLayoutManager(requireContext())
        binding.comparisonList.adapter = adapter
        binding.reviewButton.setOnClickListener {
            when {
                model.failed -> model.load(taskId, reload = true)
                model.presentation == null -> { model.pendingRefresh = true; requestStart() }
                !model.isCurrent(taskId) -> {
                    val current = SyncManager.records.value.firstOrNull { it.task.id == taskId }
                    if (current?.status == SyncStatus.CONFLICT) model.load(taskId, reload = true)
                    else { model.pendingRefresh = true; requestStart() }
                }
                else -> reviewChanges()
            }
        }
        model.load(taskId)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { model.revision.collect { render() } }
                launch { SyncManager.records.collect { render() } }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        SyncManager.refresh()
    }

    override fun onStop() {
        if (!requireActivity().isChangingConfigurations) model.cancelInspection()
        super.onStop()
    }

    override fun onDestroyView() {
        previewDialog?.dismiss()
        previewDialog = null
        binding.comparisonList.adapter = null
        _binding = null
        super.onDestroyView()
    }

    private fun render() {
        val binding = _binding ?: return
        binding.loadingProgress.isVisible = model.loading || model.busy
        val presentation = model.presentation
        val selection = model.selection
        val current = SyncManager.records.value.firstOrNull { it.task.id == taskId }
        val running = current?.status in setOf(SyncStatus.SCANNING, SyncStatus.SYNCING)
        val available = presentation != null && selection != null && model.isCurrent(taskId)
        if (available && !model.loading && !model.failed) {
            SyncManager.dismissConflictNotification(taskId, presentation!!.comparison.originalPlanFingerprint)
        }
        binding.unavailableText.isVisible = !model.loading && !available
        binding.unavailableText.setText(when {
            model.failed -> R.string.sync_resolution_load_failed
            presentation == null -> R.string.sync_resolution_unavailable
            else -> R.string.sync_resolution_outdated
        })
        binding.comparisonList.isVisible = available
        binding.selectionSummary.isVisible = available
        if (available) {
            presentation!!
            selection!!
            adapter.show(presentation, selection, model.expandedFolders, !model.busy,
                friendlyRoot(current!!.task.leftUri), friendlyRoot(current.task.rightUri),
                model.inspections, model.activeInspection)
            binding.selectionSummary.text = selection.mirrorSide?.let { side ->
                getString(R.string.sync_resolution_difference_count, presentation.differingPaths.size,
                    sideName(side), sideName(other(side)))
            } ?: getString(R.string.sync_resolution_selected, selection.choices.size, selection.roots.size)
        }
        binding.reviewButton.setText(when {
            model.busy -> R.string.sync_resolution_working
            model.failed -> R.string.sync_resolution_reload
            presentation == null -> R.string.sync_resolution_refresh
            !available && current?.status == SyncStatus.CONFLICT -> R.string.sync_resolution_reload
            !available -> R.string.sync_resolution_refresh
            else -> R.string.sync_resolution_review
        })
        binding.reviewButton.isEnabled = !model.loading && !model.busy && model.activeInspection == null && !running && current != null &&
            current.status != SyncStatus.DELETION_REVIEW &&
            (!available || selection?.resolution() != null)
    }

    private fun reviewChanges() {
        val resolution = model.selection?.resolution() ?: return
        if (!model.isCurrent(taskId)) { showToast(R.string.sync_stale_conflicts); return }
        model.busy = true
        model.changed()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val plan = withContext(Dispatchers.IO) { SyncManager.prepareResolution(taskId, resolution) }
                if (plan == null) {
                    showToast(R.string.sync_stale_conflicts)
                    model.load(taskId, reload = true)
                } else showPreview(resolution, plan)
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                showToast(R.string.sync_resolution_load_failed)
            } finally {
                model.busy = false
                model.changed()
            }
        }
    }

    private fun showPreview(resolution: SyncResolution, plan: SyncPlan) {
        val context = requireContext()
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
            addView(TextView(context).apply {
                text = getString(R.string.sync_resolution_preview_counts,
                    plan.operations.count { it.kind == SyncOperationKind.COPY },
                    plan.operations.count { it.kind == SyncOperationKind.CREATE_DIRECTORY },
                    plan.operations.count { it.kind == SyncOperationKind.DELETE })
                setTextAppearance(context, android.R.style.TextAppearance_Material_Subhead)
            })
            addView(TextView(context).apply {
                setText(R.string.sync_resolution_preview_help)
                setPadding(0, dp(8), 0, dp(8))
            })
            addView(RecyclerView(context).apply {
                layoutManager = LinearLayoutManager(context)
                adapter = OperationAdapter(plan.operations)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                minOf(dp(320), resources.displayMetrics.heightPixels / 3)))
        }
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.sync_resolution_preview_title)
            .setView(content)
            .setPositiveButton(R.string.sync_resolution_apply, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        previewDialog = dialog
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (model.busy) return@setOnClickListener
                model.busy = true
                model.changed()
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
                viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        val approved = withContext(Dispatchers.IO) {
                            SyncManager.approveResolution(taskId, resolution, plan.fingerprint)
                        }
                        dialog.dismiss()
                        if (approved) {
                            model.pendingStartFingerprint = plan.fingerprint
                            model.pendingRefresh = false
                            requestStart()
                        } else {
                            showToast(R.string.sync_stale_conflicts)
                            model.load(taskId, reload = true)
                        }
                    } catch (exception: Exception) {
                        if (exception is CancellationException) throw exception
                        dialog.dismiss()
                        showToast(R.string.sync_start_failed)
                    } finally {
                        model.busy = false
                        model.changed()
                    }
                }
            }
        }
        dialog.showWithLifecycle(viewLifecycleOwner)
    }

    private fun requestStart() {
        if (SyncManager.notificationsAllowed(requireContext())) { startPending(); return }
        MaterialAlertDialogBuilder(requireContext())
            .setMessage(R.string.sync_notification_required_message)
            .setPositiveButton(R.string.sync_notification_settings) { _, _ ->
                if (Build.VERSION.SDK_INT >= 33 &&
                    androidx.core.content.ContextCompat.checkSelfPermission(requireContext(),
                        Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    settingsLauncher.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${requireContext().packageName}")))
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithLifecycle(viewLifecycleOwner)
    }

    private fun startPending() {
        val fingerprint = model.pendingStartFingerprint
        if (!model.pendingRefresh && fingerprint == null) return
        val current = SyncManager.records.value.firstOrNull { it.task.id == taskId }
        if (fingerprint != null && (current?.pendingPlanFingerprint != fingerprint ||
                current.status != SyncStatus.CONFLICT || current.pendingResolution == null)) {
            model.pendingStartFingerprint = null
            showToast(R.string.sync_stale_conflicts)
            return
        }
        try {
            SyncManager.startNow(requireContext(), taskId, fingerprint)
            model.pendingRefresh = false
            model.pendingStartFingerprint = null
            requireActivity().finish()
        } catch (_: Exception) { showToast(R.string.sync_start_failed) }
    }

    private fun openVersion(side: SyncSide, relativePath: String, entry: SyncEntry?) {
        val task = model.task ?: return
        try {
            if (relativePath.isNotEmpty()) SyncPlanner.validateRelativePath(relativePath)
            val root = Paths.get(URI(if (side == SyncSide.LEFT) task.leftUri else task.rightUri))
            val path = if (relativePath.isEmpty()) root else SyncScanner.pathFor(root, relativePath)
            val intent = SyncPreviewIntents.create(requireContext(), path, entry?.directory == true)
            startActivitySafe(intent)
        } catch (_: Exception) { showToast(R.string.sync_resolution_load_failed) }
    }

    private inner class OperationAdapter(private val operations: List<SyncOperation>) : RecyclerView.Adapter<OperationHolder>() {
        override fun getItemCount(): Int = operations.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int): OperationHolder = OperationHolder(
            TextView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setPadding(0, dp(10), 0, dp(10))
                setTextIsSelectable(true)
            })
        override fun onBindViewHolder(holder: OperationHolder, position: Int) {
            val operation = operations[position]
            holder.text.text = when (operation.kind) {
                SyncOperationKind.COPY -> getString(if (operation.expectedTarget == null)
                    R.string.sync_resolution_copy_operation else R.string.sync_resolution_overwrite_operation,
                    sideName(operation.sourceSide!!), sideName(operation.side), operation.relativePath)
                SyncOperationKind.CREATE_DIRECTORY -> getString(R.string.sync_resolution_create_operation,
                    sideName(operation.side), operation.relativePath)
                SyncOperationKind.DELETE -> getString(R.string.sync_resolution_delete_operation,
                    sideName(operation.side), operation.relativePath)
            }
        }
    }
    private class OperationHolder(val text: TextView) : RecyclerView.ViewHolder(text)
    private fun sideName(side: SyncSide) = SyncComparisonAdapter.sideName(requireContext(), side)
    private fun other(side: SyncSide) = if (side == SyncSide.LEFT) SyncSide.RIGHT else SyncSide.LEFT
    private fun friendlyRoot(uri: String) = runCatching { Paths.get(URI(uri)).toUserFriendlyString() }.getOrDefault(uri)
    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()

    companion object {
        fun newInstance(id: String) = SyncConflictFragment().apply {
            arguments = Bundle().apply { putString(SyncTaskActivity.EXTRA_TASK_ID, id) }
        }
    }
}
