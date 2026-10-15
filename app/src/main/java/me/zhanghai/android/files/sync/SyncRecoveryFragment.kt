/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.os.Bundle
import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.core.content.ContextCompat
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java8.nio.file.Files
import java8.nio.file.LinkOption
import java8.nio.file.OpenOption
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.Paths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.databinding.SyncRecoveryFragmentBinding
import me.zhanghai.android.files.databinding.SyncRecoveryItemBinding
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.asMimeType
import me.zhanghai.android.files.file.guessFromPath
import me.zhanghai.android.files.provider.common.newInputStream
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.util.startActivitySafe

class SyncRecoveryFragment : Fragment() {
    private var _binding: SyncRecoveryFragmentBinding? = null
    private val binding get() = _binding!!
    private val model by viewModels<SyncRecoveryViewModel>()
    private val taskId get() = requireArguments().getString(SyncTaskActivity.EXTRA_TASK_ID)!!
    private var previewBusy = false
    private var lastNotice: SyncRecoveryNotice? = null
    private var pendingSyncAfterSettings = false
    private val expandedDetailItemIds = mutableSetOf<String>()
    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted && SyncManager.notificationsAllowed(requireContext())) startSyncNow()
        else showNotificationSettings()
    }
    private val settingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (pendingSyncAfterSettings) {
            pendingSyncAfterSettings = false
            if (SyncManager.notificationsAllowed(requireContext())) startSyncNow()
            else showToast(R.string.sync_notification_required_message)
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View =
        SyncRecoveryFragmentBinding.inflate(inflater, container, false).also { _binding = it }.root

    override fun onViewCreated(view: View, state: Bundle?) {
        super.onViewCreated(view, state)
        binding.recoveryScroll.layoutManager = LinearLayoutManager(requireContext())
        binding.recoveryScroll.adapter = RecoveryRowsAdapter()
        binding.cancelReadButton.setOnClickListener { model.cancelRead() }
        binding.syncNowButton.setOnClickListener {
            if (SyncManager.notificationsAllowed(requireContext())) startSyncNow()
            else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.POST_NOTIFICATIONS)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            else showNotificationSettings()
        }
        model.load(taskId)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    model.state.collect { state ->
                        render(state)
                        if (state.waitingForRecovery && taskId !in SyncManager.busyTaskIds.value) {
                            model.load(taskId, force = true)
                        }
                    }
                }
                launch {
                    SyncManager.busyTaskIds.collect { busyTaskIds ->
                        if (model.state.value.waitingForRecovery && taskId !in busyTaskIds) {
                            model.load(taskId, force = true)
                        }
                    }
                }
                launch { SyncManager.records.collect { render(model.state.value) } }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        SyncManager.refresh()
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    private fun render(state: SyncRecoveryUiState) {
        val binding = _binding ?: return
        val record = SyncManager.records.value.firstOrNull { it.task.id == taskId }
        val taskRunning = record?.status in setOf(SyncStatus.SCANNING, SyncStatus.SYNCING)
        val busy = state.loading || state.busyItemId != null || previewBusy || taskRunning
        binding.loadingProgress.isVisible = state.loading || state.busyItemId != null || previewBusy
        binding.statusText.setText(when {
            previewBusy -> R.string.sync_recovery_preview_loading
            state.waitingForRecovery -> R.string.sync_recovery_waiting
            state.loading && state.comparing ->
                R.string.sync_recovery_comparing
            state.loading -> R.string.sync_recovery_loading
            state.failed && state.comparing ->
                R.string.sync_recovery_compare_failed
            state.failed -> R.string.sync_recovery_load_failed
            state.cancelled && state.comparing ->
                R.string.sync_recovery_compare_cancelled
            state.cancelled -> R.string.sync_recovery_read_cancelled
            !state.inventoryComplete && !state.loading && !state.failed && !state.cancelled &&
                state.busyItemId == null && state.rows.isNotEmpty() ->
                R.string.sync_recovery_inventory_incomplete
            state.inventoryComplete && state.rows.isEmpty() -> R.string.sync_recovery_empty
            else -> R.string.sync_recovery_intro
        })
        binding.progressText.text = progressDescription(state)
        binding.progressText.isVisible = state.loading || state.failed || state.cancelled
        binding.recoveryScroll.isVisible = state.rows.isNotEmpty()
        (binding.recoveryScroll.adapter as? RecoveryRowsAdapter)?.let { adapter ->
            adapter.setGlobalBusy(busy)
            adapter.submitList(state.rows)
        }
        binding.syncNowButton.isVisible = state.inventoryComplete && state.rows.isEmpty()
        binding.syncNowButton.isEnabled = !busy
        binding.reloadButton.isVisible = state.failed || state.cancelled ||
            (!state.inventoryComplete && !state.loading && state.busyItemId == null)
        binding.reloadButton.isEnabled = !busy
        binding.reloadButton.setOnClickListener { model.load(taskId, force = true) }
        binding.cancelReadButton.isVisible = state.loading && !state.waitingForRecovery &&
            state.busyItemId == null && !previewBusy
        binding.cancelReadButton.isEnabled = state.loading && !state.waitingForRecovery &&
            state.busyItemId == null
        if (state.notice != null && state.notice != lastNotice) {
            when (state.notice) {
                SyncRecoveryNotice.APPLIED -> showToast(R.string.sync_recovery_applied)
                SyncRecoveryNotice.FAILED -> showApplyFailure(state.noticeFailure)
            }
            model.consumeNotice()
        }
        lastNotice = state.notice
    }

    private fun progressDescription(state: SyncRecoveryUiState): String {
        val progress = state.progress
        val readError = generateSequence(state.failure) { it.cause }
            .filterIsInstance<SyncRecoveryReadException>().firstOrNull()
        if (state.failure != null) {
            val side = readError?.side ?: progress?.side
            val path = readError?.relativePath ?: progress?.relativePath
            val detail = safeFailureDescription(state.failure)
            return if (side != null || !path.isNullOrBlank()) {
                getString(
                    R.string.sync_recovery_error_location,
                    side?.let(::sideName) ?: getString(R.string.sync_recovery_unknown_side),
                    when {
                        readError != null && readError.relativePath.isBlank() ->
                            getString(R.string.sync_root_folder)
                        path.isNullOrBlank() -> getString(R.string.sync_recovery_unknown_path)
                        else -> path
                    },
                    detail
                )
            } else {
                getString(R.string.sync_recovery_error_detail, detail)
            }
        }
        if (state.cancelled) {
            if (state.comparing) {
                return getString(R.string.sync_recovery_compare_cancelled_detail)
            }
            val discovered = progress?.takeIf { it.stage == SyncRecoveryStage.DISCOVERING }
                ?.discoveredEntries ?: state.rows.size.toLong()
            return getString(R.string.sync_recovery_cancelled_partial, discovered)
        }
        if (!state.loading || progress == null) return ""
        val location = buildString {
            progress.side?.let {
                append('\n')
                append(getString(R.string.sync_recovery_progress_side, sideName(it)))
            }
            progress.relativePath?.takeIf { it.isNotBlank() }?.let {
                append('\n')
                append(getString(R.string.sync_recovery_progress_path, it))
            }
        }
        return when (progress.stage) {
            SyncRecoveryStage.WAITING -> getString(R.string.sync_recovery_waiting) + location
            SyncRecoveryStage.DISCOVERING -> getString(
                R.string.sync_recovery_discovering, progress.discoveredEntries
            ) + location
            SyncRecoveryStage.COMPARING -> {
                val byteProgress = progress.totalBytes?.takeIf { it > 0 }?.let {
                    getString(
                        R.string.sync_recovery_checked_bytes,
                        android.text.format.Formatter.formatFileSize(requireContext(), progress.checkedBytes),
                        android.text.format.Formatter.formatFileSize(requireContext(), it)
                    )
                }
                (byteProgress ?: getString(R.string.sync_recovery_comparing)) + location
            }
        }
    }

    private fun safeFailureDescription(failure: Throwable): String {
        var cause = failure
        while (cause.cause != null &&
            (cause is SyncRecoveryReadException || cause is SyncRecoveryException)
        ) cause = cause.cause!!
        val message = cause.message.orEmpty()
            .replace(Regex("(?i)\\b(?:https?|webdavs?|davs?|sftp)://[^\\s<>\\\"]+")) {
                getString(R.string.sync_recovery_hidden_server_address)
            }
            .replace(Regex("(?i)\\b(authorization|cookie)\\s*(?:=|:)\\s*[^\\r\\n]*")) {
                "${it.groupValues[1]}=[hidden]"
            }
            .replace(Regex("(?i)\\b(password|token)(?:=|:)\\s*[^\\s,;]+")) {
                "${it.groupValues[1]}=[hidden]"
            }
            .take(MAX_ERROR_DETAIL_CHARS)
        val type = cause.javaClass.simpleName.takeIf { it.isNotBlank() }
        return when {
            message.isBlank() && type != null -> type
            message.isBlank() -> getString(R.string.sync_recovery_unknown_error)
            type == null || message.startsWith("$type:") -> message
            else -> "$type: $message"
        }
    }

    private fun bindRow(views: SyncRecoveryItemBinding, row: SyncRecoveryRowState, busy: Boolean) {
        val item = row.item
        val comparison = row.comparison
        val targetPath = row.targetRelativePath
        val displayPath = targetPath ?: item.targetRelativePath
        val detailsExpanded = item.id in expandedDetailItemIds
        views.fileNameText.text = displayPath?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: getString(R.string.sync_recovery_choose_filename_placeholder)
        views.headingText.text = getString(
            R.string.sync_recovery_item_heading, sideName(item.side), kindName(item)
        )
        val taskName = SyncManager.records.value.firstOrNull { it.task.id == taskId }?.task?.name
            .orEmpty()
        val parentPath = item.parentRelativePath.ifEmpty { getString(R.string.sync_root_folder) }
        views.contextText.text = if (taskName.isBlank()) {
            getString(R.string.sync_recovery_parent, parentPath)
        } else getString(R.string.sync_recovery_card_context, taskName, parentPath)
        if (comparison == null && !row.compareFailed) {
            views.meaningText.setText(R.string.sync_recovery_before_compare)
        } else if (comparison != null && comparison.availableActions.isNotEmpty() && !row.compareFailed) {
            views.meaningText.setText(R.string.sync_recovery_after_compare)
        } else {
            views.meaningText.text = ""
        }
        views.meaningText.isVisible = !row.compareFailed &&
            (comparison == null || comparison.availableActions.isNotEmpty())
        views.pathText.text = buildString {
            append(getString(R.string.sync_recovery_task, taskName))
            append('\n')
            append(getString(R.string.sync_recovery_parent, parentPath))
            append('\n')
            append(getString(R.string.sync_recovery_path, displayPath
                ?: getString(R.string.sync_recovery_no_record)))
            item.stageRelativePath?.let { append("\n").append(getString(R.string.sync_recovery_stage))
                .append(": ").append(it) }
            item.backupRelativePath?.let { append("\n").append(getString(R.string.sync_recovery_backup))
                .append(": ").append(it) }
            item.journal?.cleanupRelativePath?.let {
                append("\n").append(getString(R.string.sync_recovery_cleanup_source)).append(": ").append(it)
            }
            item.journal?.cleanupCaptureRelativePath?.let {
                append("\n").append(getString(R.string.sync_recovery_cleanup_capture)).append(": ").append(it)
            }
        }
        views.phaseText.isVisible = item.journal != null
        views.phaseText.text = item.journal?.let {
            getString(R.string.sync_recovery_phase, phaseName(it.phase))
        }.orEmpty()
        views.detailsContainer.isVisible = detailsExpanded
        views.detailsButton.setText(if (detailsExpanded) R.string.sync_recovery_hide_details
            else R.string.sync_recovery_show_details)
        views.detailsButton.isEnabled = true
        views.detailsButton.setOnClickListener {
            if (!expandedDetailItemIds.add(item.id)) expandedDetailItemIds.remove(item.id)
            val expanded = item.id in expandedDetailItemIds
            views.detailsContainer.isVisible = expanded
            views.detailsButton.setText(if (expanded) R.string.sync_recovery_hide_details
                else R.string.sync_recovery_show_details)
        }
        views.compareButton.isEnabled = !busy
        views.compareButton.setText(
            if (comparison == null) R.string.sync_recovery_compare else R.string.sync_recovery_compare_again
        )
        views.compareButton.setOnClickListener { model.compare(taskId, item.id) }
        views.mapButton.isVisible = targetPath == null && comparison != null
        views.mapButton.isEnabled = !busy
        views.mapButton.setText(R.string.sync_recovery_choose_name)
        views.mapButton.setOnClickListener { chooseTarget(item) }
        views.versionsText.text = renderVersions(item, comparison)
        bindCompactVersions(views.compactVersions, item, comparison)
        views.previews.removeAllViews()
        comparison?.versions.orEmpty().prioritizedDistinctVersions().filter {
            it.state == SyncRecoveryVersionState.PRESENT && it.entry?.directory == false &&
                it.sha256 != null
        }.forEach { version ->
            views.previews.addView(com.google.android.material.button.MaterialButton(requireContext()).apply {
                text = getString(R.string.sync_recovery_preview, roleName(version.role))
                isEnabled = !busy
                setOnClickListener { preview(item, comparison, version) }
            })
        }

        val actionViews = listOf(
            RecoveryActionViews(SyncRecoveryAction.CONTINUE, views.continueButton,
                views.continueDescriptionText),
            RecoveryActionViews(SyncRecoveryAction.CLEANUP, views.cleanupButton,
                views.cleanupDescriptionText),
            RecoveryActionViews(SyncRecoveryAction.RESTORE_STAGE, views.restoreStageButton,
                views.restoreStageDescriptionText),
            RecoveryActionViews(SyncRecoveryAction.RESTORE_BACKUP, views.restoreBackupButton,
                views.restoreBackupDescriptionText),
            RecoveryActionViews(SyncRecoveryAction.RESTORE_CLEANUP_CAPTURE,
                views.restoreCleanupCaptureButton, views.restoreCleanupCaptureDescriptionText)
        )
        actionViews.forEach { actionView ->
            val available = comparison != null && !row.compareFailed &&
                actionView.action in comparison.availableActions
            actionView.button.isVisible = available
            actionView.description.isVisible = available
            actionView.button.isEnabled = available && !busy
            if (available) {
                val presentation = actionPresentation(item, comparison!!, actionView.action)
                actionView.button.text = presentation.label
                actionView.button.isAllCaps = false
                actionView.description.text = presentation.description
                actionView.button.setOnClickListener {
                    confirmAction(item, comparison, actionView.action)
                }
            } else {
                actionView.button.setOnClickListener(null)
            }
        }
        val hasNoAvailableActions = comparison != null && comparison.availableActions.isEmpty()
        views.unavailableText.isVisible = row.compareFailed || hasNoAvailableActions
        if (row.compareFailed) views.unavailableText.setText(R.string.sync_recovery_compare_failed)
        else if (hasNoAvailableActions) views.unavailableText.setText(R.string.sync_recovery_no_actions)
    }

    private fun bindCompactVersions(
        container: LinearLayout,
        item: SyncRecoveryItem,
        comparison: SyncRecoveryComparison?
    ) {
        container.removeAllViews()
        val versions = comparison?.versions.orEmpty().prioritizedDistinctVersions()
        if (comparison == null || versions.isEmpty()) {
            container.addView(TextView(requireContext()).apply {
                setText(R.string.sync_recovery_compact_not_compared)
                setTextAppearance(android.R.style.TextAppearance_Material_Body1)
            })
            return
        }
        versions.forEach { version ->
            val size = when {
                version.state != SyncRecoveryVersionState.PRESENT ->
                    getString(R.string.sync_recovery_compact_no_size)
                version.entry == null -> getString(R.string.sync_recovery_compact_no_size)
                version.entry.directory -> getString(R.string.sync_recovery_compact_folder)
                else -> android.text.format.Formatter.formatFileSize(requireContext(), version.entry.size)
            }
            container.addView(TextView(requireContext()).apply {
                text = getString(R.string.sync_recovery_compact_version,
                    roleName(version.role), size, compactVersionStatus(version, comparison))
                setTextAppearance(android.R.style.TextAppearance_Material_Body1)
            })
        }
    }

    private fun compactVersionStatus(
        version: SyncRecoveryVersion,
        comparison: SyncRecoveryComparison
    ): String {
        if (version.state == SyncRecoveryVersionState.MISSING) {
            return getString(R.string.sync_recovery_compact_missing)
        }
        if (version.state == SyncRecoveryVersionState.UNREADABLE || version.entry == null) {
            return getString(R.string.sync_recovery_compact_unreadable)
        }
        if (version.role == SyncRecoveryRole.TARGET) {
            return getString(R.string.sync_recovery_compact_current)
        }
        val target = comparison.versions.firstOrNull { it.role == SyncRecoveryRole.TARGET }
        return when {
            target?.state != SyncRecoveryVersionState.PRESENT || !hasComparableContent(target) ||
                !hasComparableContent(version) ->
                getString(R.string.sync_recovery_compact_not_compared)
            !sameContent(target, version) -> getString(R.string.sync_recovery_compact_different)
            else -> getString(R.string.sync_recovery_compact_same)
        }
    }

    private fun hasComparableContent(version: SyncRecoveryVersion): Boolean =
        version.state == SyncRecoveryVersionState.PRESENT && version.entry != null &&
            version.sha256 != null

    private fun sameContent(first: SyncRecoveryVersion, second: SyncRecoveryVersion): Boolean {
        val firstEntry = first.entry ?: return false
        val secondEntry = second.entry ?: return false
        val firstSha = first.sha256 ?: return false
        val secondSha = second.sha256 ?: return false
        return firstEntry.directory == secondEntry.directory &&
            (firstEntry.directory || firstEntry.size == secondEntry.size) && firstSha == secondSha
    }

    private fun List<SyncRecoveryVersion>.prioritizedDistinctVersions() =
        sortedBy { version -> RECOVERY_VERSION_PRIORITY.indexOf(version.role) }
            .distinctBy { it.side to it.relativePath }

    private fun actionPresentation(
        item: SyncRecoveryItem,
        comparison: SyncRecoveryComparison,
        action: SyncRecoveryAction
    ): RecoveryActionPresentation {
        val journal = item.journal
        val target = comparison.versions.firstOrNull { it.role == SyncRecoveryRole.TARGET }
        val targetPresent = target?.state == SyncRecoveryVersionState.PRESENT && target.entry != null
        val targetAlreadyPublished = targetMatchesRecordedCopy(item, comparison)
        val removedRoles = comparison.removedArtifactRoles[action].orEmpty()
        val removedTemporaryVersions = removedRoles.any { role ->
            isTemporaryArtifactRole(role) && findVersion(item, comparison, role)?.let {
                it.state == SyncRecoveryVersionState.PRESENT && it.entry != null
            } == true
        }
        val cleanupArtifact = journal?.cleanupRelativePath?.let {
            findVersion(item, comparison, SyncRecoveryRole.CLEANUP_SOURCE)
        }
        val cleanupCapture = findVersion(item, comparison, SyncRecoveryRole.CLEANUP_CAPTURE)
        val cleanupPaths = setOfNotNull(journal?.cleanupRelativePath, journal?.cleanupCaptureRelativePath)
        val otherReviewedTemporaryVersionPresent = comparison.versions.any {
            isTemporaryArtifactRole(it.role) && it.relativePath !in cleanupPaths &&
                it.state == SyncRecoveryVersionState.PRESENT && it.entry != null
        }
        val cleanupFilesAlreadyGone = journal?.cleanupRelativePath != null &&
            cleanupArtifact?.state == SyncRecoveryVersionState.MISSING &&
            cleanupCapture?.state == SyncRecoveryVersionState.MISSING &&
            !otherReviewedTemporaryVersionPresent

        return when (action) {
            SyncRecoveryAction.CONTINUE -> when {
                journal?.cleanupRelativePath != null && journal.cleanupRequiresMissingTarget &&
                    cleanupFilesAlreadyGone -> RecoveryActionPresentation(
                    getString(R.string.sync_recovery_finish_deletion_cleanup),
                    getString(R.string.sync_recovery_deletion_cleanup_record_only_description)
                )
                journal?.cleanupRelativePath != null && cleanupFilesAlreadyGone -> RecoveryActionPresentation(
                    getString(R.string.sync_recovery_finish_cleanup),
                    getString(R.string.sync_recovery_cleanup_record_only_description)
                )
                journal?.cleanupRelativePath != null && journal.cleanupRequiresMissingTarget ->
                    RecoveryActionPresentation(
                        getString(R.string.sync_recovery_finish_deletion_cleanup),
                        getString(R.string.sync_recovery_deletion_cleanup_description)
                    )
                journal?.cleanupRelativePath != null && cleanupArtifact?.state ==
                    SyncRecoveryVersionState.MISSING && cleanupCapture?.state ==
                    SyncRecoveryVersionState.MISSING -> RecoveryActionPresentation(
                    getString(R.string.sync_recovery_resume_cleanup),
                    getString(R.string.sync_recovery_resume_cleanup_remaining_description)
                )
                journal?.cleanupRelativePath != null -> RecoveryActionPresentation(
                    getString(R.string.sync_recovery_resume_cleanup),
                    getString(R.string.sync_recovery_resume_cleanup_description)
                )
                journal?.kind == SyncRecoveryKind.DELETE && targetPresent -> RecoveryActionPresentation(
                    getString(R.string.sync_recovery_finish_deletion),
                    getString(R.string.sync_recovery_finish_deletion_description)
                )
                journal?.kind == SyncRecoveryKind.DELETE -> RecoveryActionPresentation(
                    getString(R.string.sync_recovery_finish_deletion_cleanup),
                    getString(R.string.sync_recovery_finish_deletion_cleanup_description)
                )
                targetAlreadyPublished -> RecoveryActionPresentation(
                    getString(R.string.sync_recovery_finish_cleanup),
                    getString(if (journal == null) {
                        R.string.sync_recovery_legacy_already_published_description
                    } else R.string.sync_recovery_already_published_description)
                )
                else -> RecoveryActionPresentation(
                    getString(R.string.sync_recovery_finish_copy),
                    getString(R.string.sync_recovery_finish_copy_description)
                )
            }
            SyncRecoveryAction.CLEANUP -> when {
                targetPresent -> RecoveryActionPresentation(
                    getString(R.string.sync_recovery_keep_current_file),
                    if (removedTemporaryVersions) getString(R.string.sync_recovery_keep_current_description)
                    else getString(R.string.sync_recovery_keep_current_record_only_description)
                )
                removedTemporaryVersions -> RecoveryActionPresentation(
                    getString(R.string.sync_recovery_remove_temporary),
                    getString(R.string.sync_recovery_remove_temporary_description)
                )
                else -> RecoveryActionPresentation(
                    getString(R.string.sync_recovery_clear_record),
                    getString(R.string.sync_recovery_clear_record_description)
                )
            }
            SyncRecoveryAction.RESTORE_STAGE,
            SyncRecoveryAction.RESTORE_BACKUP,
            SyncRecoveryAction.RESTORE_CLEANUP_CAPTURE -> {
                val role = restoreRole(action)!!
                val version = findVersion(item, comparison, role)
                val size = version?.entry?.takeIf { !it.directory }?.let {
                    android.text.format.Formatter.formatFileSize(requireContext(), it.size)
                } ?: version?.entry?.takeIf { it.directory }?.let {
                    getString(R.string.sync_recovery_compact_folder)
                } ?: getString(R.string.sync_recovery_compact_no_size)
                RecoveryActionPresentation(
                    actionName(action),
                    getString(R.string.sync_recovery_restore_description, roleName(role), size)
                )
            }
        }
    }

    private fun restoreRole(action: SyncRecoveryAction) = when (action) {
        SyncRecoveryAction.RESTORE_STAGE -> SyncRecoveryRole.STAGE
        SyncRecoveryAction.RESTORE_BACKUP -> SyncRecoveryRole.BACKUP
        SyncRecoveryAction.RESTORE_CLEANUP_CAPTURE -> SyncRecoveryRole.CLEANUP_CAPTURE
        else -> null
    }

    private fun isTemporaryArtifactRole(role: SyncRecoveryRole) = when (role) {
        SyncRecoveryRole.STAGE, SyncRecoveryRole.BACKUP,
        SyncRecoveryRole.CLEANUP_SOURCE, SyncRecoveryRole.CLEANUP_CAPTURE -> true
        else -> false
    }

    private fun findVersion(
        item: SyncRecoveryItem,
        comparison: SyncRecoveryComparison,
        role: SyncRecoveryRole
    ): SyncRecoveryVersion? {
        comparison.versions.firstOrNull { it.role == role }?.let { return it }
        if (role != SyncRecoveryRole.CLEANUP_SOURCE) return null
        val cleanupPath = item.journal?.cleanupRelativePath ?: return null
        return comparison.versions.firstOrNull {
            it.role in setOf(SyncRecoveryRole.STAGE, SyncRecoveryRole.BACKUP) &&
                it.side == item.side && it.relativePath == cleanupPath
        }
    }

    private fun matchesExpected(
        version: SyncRecoveryVersion,
        expected: SyncEntry,
        expectedSha256: String?
    ): Boolean = version.state == SyncRecoveryVersionState.PRESENT && version.entry == expected &&
        (!expected.directory || version.sha256 != null) &&
        (expectedSha256 == null || version.sha256 == expectedSha256)

    private fun targetMatchesRecordedCopy(
        item: SyncRecoveryItem,
        comparison: SyncRecoveryComparison
    ): Boolean {
        val target = comparison.versions.firstOrNull { it.role == SyncRecoveryRole.TARGET } ?: return false
        val journal = item.journal
        if (journal?.kind == SyncRecoveryKind.COPY && journal.expectedSource != null) {
            return matchesExpected(target, journal.expectedSource, journal.expectedSourceSha256)
        }
        if (journal != null) return false
        val source = comparison.versions.firstOrNull { it.role == SyncRecoveryRole.SOURCE } ?: return false
        val sourceEntry = source.entry ?: return false
        val sourceSha = source.sha256 ?: return false
        return matchesExpected(source, sourceEntry, sourceSha) &&
            matchesExpected(target, sourceEntry, sourceSha)
    }

    private data class RecoveryActionViews(
        val action: SyncRecoveryAction,
        val button: com.google.android.material.button.MaterialButton,
        val description: TextView
    )

    private data class RecoveryActionPresentation(val label: String, val description: String)

    private fun renderVersions(item: SyncRecoveryItem, comparison: SyncRecoveryComparison?): String {
        if (comparison == null) return getString(R.string.sync_recovery_not_compared)
        val byRole = comparison?.versions.orEmpty().associateBy { it.role }
        val roles = listOf(
            SyncRecoveryRole.SOURCE, SyncRecoveryRole.TARGET,
            SyncRecoveryRole.STAGE, SyncRecoveryRole.BACKUP,
            SyncRecoveryRole.CLEANUP_SOURCE, SyncRecoveryRole.CLEANUP_CAPTURE
        )
        return buildString {
            roles.forEachIndexed { index, role ->
                if (index != 0) append("\n\n")
                val version = byRole[role]
                    ?: if (role == SyncRecoveryRole.CLEANUP_SOURCE) {
                        val cleanupPath = item.journal?.cleanupRelativePath
                        comparison.versions.firstOrNull {
                            (it.role == SyncRecoveryRole.STAGE || it.role == SyncRecoveryRole.BACKUP) &&
                                it.side == item.side && it.relativePath == cleanupPath
                        }
                    } else null
                val rolePath = when (role) {
                    SyncRecoveryRole.SOURCE -> item.journal?.sourceRelativePath
                    SyncRecoveryRole.TARGET -> comparison?.targetRelativePath ?: item.targetRelativePath
                    SyncRecoveryRole.STAGE -> item.stageRelativePath
                    SyncRecoveryRole.BACKUP -> item.backupRelativePath
                    SyncRecoveryRole.CLEANUP_SOURCE -> item.journal?.cleanupRelativePath
                    SyncRecoveryRole.CLEANUP_CAPTURE -> item.journal?.cleanupCaptureRelativePath
                }
                val side = version?.side ?: when (role) {
                    SyncRecoveryRole.SOURCE -> item.journal?.sourceSide ?: item.side
                    else -> item.side
                }
                append(getString(R.string.sync_recovery_version, roleName(role), sideName(side)))
                append('\n')
                append(rolePath ?: version?.relativePath
                    ?: getString(R.string.sync_recovery_version_unavailable))
                append('\n')
                when {
                    comparison == null -> append(getString(R.string.sync_recovery_version_unavailable))
                    version == null -> append(getString(
                        if (rolePath != null) R.string.sync_recovery_version_missing
                        else R.string.sync_recovery_version_unavailable
                    ))
                    version.state == SyncRecoveryVersionState.MISSING ->
                        append(getString(R.string.sync_recovery_version_missing))
                    version.state == SyncRecoveryVersionState.UNREADABLE ||
                        version.entry == null ->
                        append(getString(R.string.sync_recovery_version_unreadable))
                    version.entry.directory -> append(getString(
                        R.string.sync_recovery_version_directory,
                        version.sha256 ?: version.entry.digest.ifBlank {
                            getString(R.string.sync_recovery_version_unavailable)
                        }
                    ))
                    else -> append(getString(
                        R.string.sync_recovery_version_file,
                        version.entry.size,
                        version.sha256 ?: version.entry.digest.ifBlank {
                            getString(R.string.sync_recovery_version_unavailable)
                        }
                    ))
                }
            }
            val target = byRole[SyncRecoveryRole.TARGET]
            if (target != null && hasComparableContent(target)) {
                comparison?.versions.orEmpty().filter {
                    it.role != SyncRecoveryRole.TARGET && hasComparableContent(it)
                }.forEach { other ->
                    append("\n\n")
                    append(getString(
                        if (sameContent(target, other)) R.string.sync_recovery_same
                        else R.string.sync_recovery_different,
                        roleName(other.role)
                    ))
                }
            }
        }
    }

    private fun chooseTarget(item: SyncRecoveryItem) {
        val candidates = item.candidateTargetPaths
        val options = candidates + getString(R.string.sync_recovery_enter_name)
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_recovery_choose_name)
            .setItems(options.toTypedArray()) { _, which ->
                if (which < candidates.size) model.mapTarget(taskId, item.id, candidates[which])
                else promptForFilename(item)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithLifecycle(viewLifecycleOwner)
    }

    private fun promptForFilename(item: SyncRecoveryItem) {
        val input = EditText(requireContext()).apply {
            hint = getString(R.string.sync_recovery_filename_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(true)
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_recovery_filename_title)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val name = input.text.toString().trim()
                if (!isSingleFilename(name)) {
                    showToast(R.string.sync_recovery_filename_invalid)
                    return@setPositiveButton
                }
                val path = if (item.parentRelativePath.isEmpty()) name
                    else "${item.parentRelativePath}/$name"
                model.mapTarget(taskId, item.id, name, path)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithLifecycle(viewLifecycleOwner)
    }

    private fun isSingleFilename(value: String): Boolean =
        value.isNotBlank() && value != "." && value != ".." &&
            '/' !in value && '\\' !in value && '\u0000' !in value

    private fun startSyncNow() {
        try {
            SyncManager.startNow(requireContext(), taskId)
            requireActivity().finish()
        } catch (_: Exception) {
            showToast(R.string.sync_start_failed)
        }
    }

    private fun showNotificationSettings() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_notification_required_title)
            .setMessage(R.string.sync_notification_required_message)
            .setPositiveButton(R.string.sync_open_settings) { _, _ ->
                val context = requireContext()
                val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                } else {
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null))
                }
                pendingSyncAfterSettings = true
                settingsLauncher.launch(intent)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithLifecycle(viewLifecycleOwner)
    }

    private fun confirmAction(
        item: SyncRecoveryItem,
        comparison: SyncRecoveryComparison,
        action: SyncRecoveryAction
    ) {
        if (action !in comparison.availableActions) return
        val removedRoles = comparison.removedArtifactRoles[action].orEmpty()
        val removableRoles = removedRoles.filter(::isTemporaryArtifactRole)
        val removedArtifacts = removableRoles.joinToString("\n") { role ->
            val version = findVersion(item, comparison, role)
            val path = version?.relativePath ?: when (role) {
                SyncRecoveryRole.STAGE -> item.stageRelativePath
                SyncRecoveryRole.BACKUP -> item.backupRelativePath
                SyncRecoveryRole.CLEANUP_SOURCE -> item.journal?.cleanupRelativePath
                SyncRecoveryRole.CLEANUP_CAPTURE -> item.journal?.cleanupCaptureRelativePath
                else -> null
            }
            val detail = when {
                version == null || version.state == SyncRecoveryVersionState.MISSING ->
                    getString(R.string.sync_recovery_version_missing)
                version.state == SyncRecoveryVersionState.UNREADABLE ->
                    getString(R.string.sync_recovery_version_unreadable)
                version.entry == null -> getString(R.string.sync_recovery_version_unavailable)
                version.entry.directory -> getString(
                    R.string.sync_recovery_version_directory,
                    version.sha256 ?: version.entry.digest
                )
                else -> getString(
                    R.string.sync_recovery_version_file,
                    version.entry.size,
                    version.sha256 ?: version.entry.digest
                )
            }
            "${roleName(role)}: ${path.orEmpty()} · $detail"
        }
        val original = comparison.targetRelativePath ?: return
        val currentTargetVersion = comparison.versions.firstOrNull { it.role == SyncRecoveryRole.TARGET }
        val currentTarget = currentTargetVersion?.let(::versionDescription)
            ?: getString(R.string.sync_recovery_version_missing)
        val isContinuingCleanup = action == SyncRecoveryAction.CONTINUE &&
            item.journal?.cleanupRelativePath != null
        val targetAlreadyPublished = targetMatchesRecordedCopy(item, comparison)
        val removedOriginal = currentTargetVersion?.takeIf {
            action == SyncRecoveryAction.CONTINUE && !isContinuingCleanup &&
                item.journal?.kind == SyncRecoveryKind.DELETE &&
                it.state == SyncRecoveryVersionState.PRESENT
        }?.let { "${roleName(SyncRecoveryRole.TARGET)}: ${versionDescription(it)}" }
        val removed = listOfNotNull(removedOriginal, removedArtifacts.takeIf { it.isNotBlank() })
            .joinToString("\n").ifBlank {
                getString(if (action == SyncRecoveryAction.CLEANUP) {
                    R.string.sync_recovery_no_temporary_removal
                } else {
                    R.string.sync_recovery_no_temporary_files_removed
                })
            }
        val restoreRole = when (action) {
            SyncRecoveryAction.RESTORE_STAGE,
            SyncRecoveryAction.RESTORE_BACKUP,
            SyncRecoveryAction.RESTORE_CLEANUP_CAPTURE -> restoreRole(action)
            else -> null
        }
        val restoreVersion = when {
            isContinuingCleanup && actionPresentation(item, comparison, action).label ==
                getString(R.string.sync_recovery_finish_cleanup) ->
                getString(R.string.sync_recovery_cleanup_record_only_description)
            isContinuingCleanup -> getString(R.string.sync_recovery_continue_cleanup)
            action == SyncRecoveryAction.CONTINUE && item.journal?.kind == SyncRecoveryKind.DELETE ->
                getString(if (currentTargetVersion?.state == SyncRecoveryVersionState.PRESENT) {
                    R.string.sync_recovery_continue_delete
                } else R.string.sync_recovery_finish_deletion_cleanup_description)
            action == SyncRecoveryAction.CONTINUE && targetAlreadyPublished ->
                getString(if (item.journal == null) {
                    R.string.sync_recovery_legacy_already_published_description
                } else R.string.sync_recovery_already_published_description)
            action == SyncRecoveryAction.CONTINUE -> {
                val result = comparison.versions.firstOrNull {
                    it.role == SyncRecoveryRole.STAGE &&
                        it.state == SyncRecoveryVersionState.PRESENT && it.sha256 != null
                } ?: comparison.versions.firstOrNull {
                    it.role == SyncRecoveryRole.TARGET &&
                        it.state == SyncRecoveryVersionState.PRESENT && it.sha256 != null
                }
                result?.let { getString(R.string.sync_recovery_continue_copy, versionDescription(it)) }
                    ?: getString(R.string.sync_recovery_no_restore)
            }
            else -> restoreRole?.let { role ->
                comparison.versions.firstOrNull { it.role == role }?.let(::versionDescription)
                    ?: getString(R.string.sync_recovery_version_missing)
            } ?: getString(R.string.sync_recovery_no_restore)
        }
        val presentation = actionPresentation(item, comparison, action)
        val label = presentation.label
        val compactRemovedArtifacts = distinctRemovalVersions(item, comparison, removableRoles)
            .joinToString("\n") { compactRoleAndSize(it) }
            .ifBlank { getString(R.string.sync_recovery_no_temporary_files_removed) }
        val compactMessage = getString(
            R.string.sync_recovery_confirm_effect,
            original.substringAfterLast('/'), label, presentation.description,
            compactRoleAndSize(currentTargetVersion), compactRemovedArtifacts
        )
        val fullDetails = getString(
            R.string.sync_recovery_confirm_message, label, original,
            currentTarget, restoreVersion, removed
        ) + "\n\n" + renderVersions(item, comparison)
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_recovery_confirm_title)
            .setMessage(compactMessage)
            .setPositiveButton(label) { _, _ -> model.apply(taskId, item.id, action) }
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.sync_recovery_confirm_details, null)
            .create()
        dialog.showWithLifecycle(viewLifecycleOwner)
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            if (isAdded) showConfirmationDetails(fullDetails)
        }
    }

    private fun showConfirmationDetails(message: String) {
        if (!isAdded) return
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_recovery_confirm_details_title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .create()
        dialog.setOnShowListener {
            dialog.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
        }
        dialog.showWithLifecycle(viewLifecycleOwner)
    }

    private fun distinctRemovalVersions(
        item: SyncRecoveryItem,
        comparison: SyncRecoveryComparison,
        roles: Collection<SyncRecoveryRole>
    ): List<SyncRecoveryVersion> {
        val seen = mutableSetOf<Pair<SyncSide, String>>()
        return roles.sortedBy { RECOVERY_VERSION_PRIORITY.indexOf(it) }
            .mapNotNull { findVersion(item, comparison, it) }
            .filter { it.state == SyncRecoveryVersionState.PRESENT && it.entry != null }
            .filter { seen.add(it.side to it.relativePath) }
    }

    private fun compactRoleAndSize(version: SyncRecoveryVersion?): String {
        if (version == null || version.state == SyncRecoveryVersionState.MISSING) {
            return getString(R.string.sync_recovery_compact_missing)
        }
        if (version.state == SyncRecoveryVersionState.UNREADABLE || version.entry == null) {
            return getString(R.string.sync_recovery_compact_unreadable)
        }
        val size = if (version.entry.directory) getString(R.string.sync_recovery_compact_folder)
            else android.text.format.Formatter.formatFileSize(requireContext(), version.entry.size)
        return getString(R.string.sync_recovery_role_size, roleName(version.role), size)
    }

    private fun preview(
        item: SyncRecoveryItem,
        comparison: SyncRecoveryComparison?,
        version: SyncRecoveryVersion
    ) {
        val displayPath = comparison?.targetRelativePath ?: item.targetRelativePath ?: version.relativePath
        val inferredMimeType = MimeType.guessFromPath(displayPath)
        if (!inferredMimeType.isRecoveryPreviewType()) {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.sync_recovery_preview_as_title)
                .setMessage(R.string.sync_recovery_preview_as_help)
                .setItems(R.array.sync_recovery_preview_type_entries) { _, which ->
                    val mimeType = when (which) {
                        0 -> "image/png".asMimeType()
                        1 -> "audio/mpeg".asMimeType()
                        2 -> "video/mp4".asMimeType()
                        3 -> MimeType.TEXT_PLAIN
                        else -> return@setItems
                    }
                    preview(version, displayPath, mimeType)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .showWithLifecycle(viewLifecycleOwner)
            return
        }
        preview(version, displayPath, inferredMimeType)
    }

    private fun preview(
        version: SyncRecoveryVersion,
        displayPath: String,
        mimeType: MimeType
    ) {
        val task = SyncManager.records.value.firstOrNull { it.task.id == taskId }?.task ?: return
        val digest = version.sha256 ?: return
        val context = requireContext().applicationContext
        previewBusy = true
        render(model.state.value)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val rootUri = if (version.side == SyncSide.LEFT) task.leftUri else task.rightUri
                    val expected = version.entry?.copy(digest = digest) ?: throw PreviewChangedException()
                    if (mimeType.type == "text") {
                        readVerifiedText(rootUri, version.relativePath, expected, digest)
                    } else {
                        val inspected = SyncMediaInspector.inspect(
                            context, rootUri, version.relativePath, expected,
                            mimeTypeOverride = mimeType
                        )
                        PreviewResult.Media(requirePreviewableInspection(inspected, digest))
                    }
                }
                when (result) {
                    is PreviewResult.Text -> showTextPreview(
                        roleName(version.role), displayPath, version.relativePath, result
                    )
                    is PreviewResult.Media -> {
                        when (result.status) {
                            SyncMediaInspectionStatus.SAMPLE_OK -> {
                                showToast(R.string.sync_recovery_media_sample_ok)
                                val rootUri = if (version.side == SyncSide.LEFT) task.leftUri else task.rightUri
                                val root = SyncScanner.validateRoot(Paths.get(URI.create(rootUri)))
                                val path = SyncScanner.pathFor(root, version.relativePath)
                                startActivitySafe(SyncPreviewIntents.create(
                                    requireContext(), path, false, mimeType
                                ))
                            }
                            SyncMediaInspectionStatus.CORRUPTION_DETECTED ->
                                showPreviewFailure(R.string.sync_recovery_media_corruption_detected)
                            SyncMediaInspectionStatus.DECODE_FAILED ->
                                showPreviewFailure(R.string.sync_recovery_media_decode_failed)
                            SyncMediaInspectionStatus.UNSUPPORTED ->
                                showPreviewFailure(R.string.sync_recovery_media_unsupported)
                            SyncMediaInspectionStatus.TIMEOUT ->
                                showPreviewFailure(R.string.sync_recovery_media_timeout)
                            SyncMediaInspectionStatus.CHANGED,
                            SyncMediaInspectionStatus.UNREADABLE ->
                                showPreviewFailure(R.string.sync_recovery_preview_unreadable)
                        }
                    }
                }
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                showPreviewFailure(when (exception) {
                    is PreviewChangedException -> R.string.sync_recovery_preview_stale
                    is PreviewUnreadableException -> R.string.sync_recovery_preview_unreadable
                    is InvalidTextPreviewException -> R.string.sync_recovery_text_binary
                    else -> R.string.sync_recovery_preview_unreadable
                })
            } finally {
                previewBusy = false
                if (_binding != null) render(model.state.value)
            }
        }
    }

    private fun requirePreviewableInspection(
        result: SyncMediaInspectionResult,
        expectedDigest: String
    ): SyncMediaInspectionStatus {
        if (result.status == SyncMediaInspectionStatus.UNREADABLE) throw PreviewUnreadableException()
        if (result.status == SyncMediaInspectionStatus.CHANGED || result.actualDigest != expectedDigest) {
            throw PreviewChangedException()
        }
        return result.status
    }

    private fun showPreviewFailure(@StringRes messageRes: Int) {
        showPersistentMessage { getString(messageRes) }
    }

    private fun showApplyFailure(failure: Throwable?) {
        showPersistentMessage {
            buildString {
                append(getString(R.string.sync_recovery_apply_failed))
                failure?.let {
                    append("\n\n")
                    append(safeFailureDescription(it))
                }
            }
        }
    }

    private fun showPersistentMessage(message: () -> CharSequence) {
        val host = activity ?: return
        if (!isAdded || _binding == null || host.isFinishing || host.isDestroyed) return
        MaterialAlertDialogBuilder(host)
            .setMessage(message())
            .setPositiveButton(android.R.string.ok, null)
            .showWithLifecycle(viewLifecycleOwner)
    }

    private fun showTextPreview(
        role: String,
        mappedPath: String,
        artifactPath: String,
        result: PreviewResult.Text
    ) {
        val text = buildString {
            append(result.value)
            if (result.truncated) {
                append("\n\n")
                append(getString(R.string.sync_recovery_text_truncated))
            }
        }
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(
                R.string.sync_recovery_text_title, role, mappedPath, artifactPath
            ))
            .setMessage(text)
            .setPositiveButton(android.R.string.ok, null)
            .create()
        dialog.setOnShowListener {
            dialog.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
        }
        dialog.showWithLifecycle(viewLifecycleOwner)
    }

    private fun sideName(side: SyncSide) =
        getString(if (side == SyncSide.LEFT) R.string.sync_side_left else R.string.sync_side_right)

    private fun roleName(role: SyncRecoveryRole) = getString(when (role) {
        SyncRecoveryRole.SOURCE -> R.string.sync_recovery_source
        SyncRecoveryRole.TARGET -> R.string.sync_recovery_target
        SyncRecoveryRole.STAGE -> R.string.sync_recovery_stage
        SyncRecoveryRole.BACKUP -> R.string.sync_recovery_backup
        SyncRecoveryRole.CLEANUP_SOURCE -> R.string.sync_recovery_cleanup_source
        SyncRecoveryRole.CLEANUP_CAPTURE -> R.string.sync_recovery_cleanup_capture
    })

    private fun actionName(action: SyncRecoveryAction) = getString(when (action) {
        SyncRecoveryAction.RESTORE_STAGE -> R.string.sync_recovery_restore_stage
        SyncRecoveryAction.RESTORE_BACKUP -> R.string.sync_recovery_restore_backup
        SyncRecoveryAction.RESTORE_CLEANUP_CAPTURE -> R.string.sync_recovery_restore_cleanup_capture
        SyncRecoveryAction.CONTINUE -> R.string.sync_recovery_continue
        SyncRecoveryAction.CLEANUP -> R.string.sync_recovery_cleanup
    })

    private fun versionDescription(version: SyncRecoveryVersion): String {
        val detail = when {
            version.state == SyncRecoveryVersionState.MISSING ->
                getString(R.string.sync_recovery_version_missing)
            version.state == SyncRecoveryVersionState.UNREADABLE ->
                getString(R.string.sync_recovery_version_unreadable)
            version.entry == null -> getString(R.string.sync_recovery_version_unavailable)
            version.entry.directory -> getString(
                R.string.sync_recovery_version_directory,
                version.sha256 ?: version.entry.digest
            )
            else -> getString(
                R.string.sync_recovery_version_file,
                version.entry.size,
                version.sha256 ?: version.entry.digest
            )
        }
        return "${version.relativePath} · $detail"
    }

    private fun phaseName(phase: SyncRecoveryPhase) = getString(when (phase) {
        SyncRecoveryPhase.PREPARED -> R.string.sync_recovery_phase_prepared
        SyncRecoveryPhase.STAGING -> R.string.sync_recovery_phase_staging
        SyncRecoveryPhase.STAGED -> R.string.sync_recovery_phase_staged
        SyncRecoveryPhase.CAPTURING_TARGET -> R.string.sync_recovery_phase_capturing_target
        SyncRecoveryPhase.BACKUP_CAPTURED -> R.string.sync_recovery_phase_backup_captured
        SyncRecoveryPhase.PUBLISHING -> R.string.sync_recovery_phase_publishing
        SyncRecoveryPhase.PUBLISHED -> R.string.sync_recovery_phase_published
        SyncRecoveryPhase.CLEANING_BACKUP -> R.string.sync_recovery_phase_cleaning_backup
        SyncRecoveryPhase.ROLLING_BACK -> R.string.sync_recovery_phase_rolling_back
    })

    private fun kindName(item: SyncRecoveryItem) = getString(
        if (item.journal?.kind == SyncRecoveryKind.DELETE) R.string.sync_recovery_kind_delete
        else R.string.sync_recovery_kind_copy
    )

    private inner class RecoveryRowsAdapter : ListAdapter<SyncRecoveryRowState, RecoveryRowViewHolder>(
        RecoveryRowDiff
    ) {
        private var globalBusy = false

        fun setGlobalBusy(busy: Boolean) {
            if (globalBusy == busy) return
            globalBusy = busy
            if (itemCount > 0) notifyItemRangeChanged(0, itemCount)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecoveryRowViewHolder =
            RecoveryRowViewHolder(SyncRecoveryItemBinding.inflate(
                LayoutInflater.from(parent.context), parent, false
            ))

        override fun onBindViewHolder(holder: RecoveryRowViewHolder, position: Int) {
            bindRow(holder.binding, getItem(position), globalBusy)
        }
    }

    private class RecoveryRowViewHolder(val binding: SyncRecoveryItemBinding) :
        RecyclerView.ViewHolder(binding.root)

    private object RecoveryRowDiff : DiffUtil.ItemCallback<SyncRecoveryRowState>() {
        override fun areItemsTheSame(oldItem: SyncRecoveryRowState, newItem: SyncRecoveryRowState) =
            oldItem.item.id == newItem.item.id

        override fun areContentsTheSame(oldItem: SyncRecoveryRowState, newItem: SyncRecoveryRowState) =
            oldItem == newItem
    }

    private sealed interface PreviewResult {
        data class Text(val value: String, val truncated: Boolean) : PreviewResult
        data class Media(val status: SyncMediaInspectionStatus) : PreviewResult
    }

    private fun readVerifiedText(
        rootUri: String,
        relativePath: String,
        expected: SyncEntry,
        expectedDigest: String
    ): PreviewResult.Text {
        val root = SyncScanner.validateRoot(Paths.get(URI.create(rootUri)))
        val path = SyncScanner.pathFor(root, relativePath)
        SyncScanner.validateAncestors(root, path, includeLeaf = false)
        val before = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!before.isRegularFile || before.isSymbolicLink || before.isOther) throw PreviewChangedException()
        SyncScanner.requireSafeAttributes(path, before)
        val digest = MessageDigest.getInstance("SHA-256")
        val prefix = ByteArrayOutputStream(MAX_TEXT_PREVIEW_BYTES)
        var total = 0L
        val buffer = ByteArray(8192)
        path.newInputStream(LinkOption.NOFOLLOW_LINKS as OpenOption).use { input ->
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                digest.update(buffer, 0, count)
                val remaining = MAX_TEXT_PREVIEW_BYTES - prefix.size()
                if (remaining > 0) prefix.write(buffer, 0, minOf(count, remaining))
            }
        }
        if (SyncScanner.validateRoot(root) != root) throw PreviewChangedException()
        SyncScanner.validateAncestors(root, path, includeLeaf = false)
        val after = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!sameSnapshot(before, after) || total != expected.size || expected.digest != expectedDigest ||
            digest.digest().toHexLowercase() != expectedDigest
        ) throw PreviewChangedException()
        val bytes = prefix.toByteArray()
        if (bytes.contains(0.toByte())) throw InvalidTextPreviewException()
        val text = try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) {
            throw InvalidTextPreviewException()
        }
        return PreviewResult.Text(text, total > bytes.size)
    }

    private fun sameSnapshot(before: BasicFileAttributes, after: BasicFileAttributes): Boolean =
        before.isRegularFile && after.isRegularFile && before.size() == after.size() &&
            before.lastModifiedTime() == after.lastModifiedTime() &&
            (before.fileKey() == null || before.fileKey() == after.fileKey())

    private fun ByteArray.toHexLowercase(): String = joinToString("") {
        "%02x".format(it.toInt() and 0xff)
    }

    private class PreviewChangedException : Exception()
    private class PreviewUnreadableException : Exception()
    private class InvalidTextPreviewException : Exception()

    private fun MimeType.isRecoveryPreviewType(): Boolean =
        type in setOf("image", "audio", "video", "text")

    companion object {
        private const val MAX_TEXT_PREVIEW_BYTES = 64 * 1024
        private const val MAX_ERROR_DETAIL_CHARS = 180
        private val RECOVERY_VERSION_PRIORITY = listOf(
            SyncRecoveryRole.TARGET, SyncRecoveryRole.STAGE, SyncRecoveryRole.BACKUP,
            SyncRecoveryRole.CLEANUP_SOURCE, SyncRecoveryRole.CLEANUP_CAPTURE, SyncRecoveryRole.SOURCE
        )

        fun newInstance(taskId: String) = SyncRecoveryFragment().apply {
            arguments = Bundle().apply { putString(SyncTaskActivity.EXTRA_TASK_ID, taskId) }
        }
    }
}
