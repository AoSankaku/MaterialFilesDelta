/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.compat.themeResIdCompat
import me.zhanghai.android.files.databinding.SyncLogEventItemBinding
import me.zhanghai.android.files.databinding.SyncLogsDialogBinding
import me.zhanghai.android.files.util.showToast

/** A run-oriented, bounded, and copyable view of the retained sync log. */
class SyncLogsDialogFragment : AppCompatDialogFragment() {
    private val taskId: String get() = requireArguments().getString(ARG_TASK_ID)!!

    private lateinit var binding: SyncLogsDialogBinding
    private lateinit var adapter: EventAdapter
    private var rawLogs: List<SyncLog> = emptyList()
    private var runs: List<SyncLogRun> = emptyList()
    private var selectedKey: String? = null
    private var detailsExpanded = false
    private var isLoading = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(STYLE_NORMAL, requireActivity().themeResIdCompat)
        selectedKey = savedInstanceState?.getString(STATE_SELECTED_KEY)
        detailsExpanded = savedInstanceState?.getBoolean(STATE_DETAILS_EXPANDED) == true
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        binding = SyncLogsDialogBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.logsToolbar.apply {
            setTitle(R.string.sync_logs_title)
            setNavigationIcon(R.drawable.close_icon_control_normal_24dp)
            setNavigationContentDescription(R.string.sync_logs_close)
            setNavigationOnClickListener { dismiss() }
            inflateMenu(R.menu.sync_logs)
            setOnMenuItemClickListener { item -> onMenuItem(item.itemId) }
        }
        adapter = EventAdapter()
        binding.logsList.layoutManager = LinearLayoutManager(requireContext())
        binding.logsList.adapter = adapter
        binding.logsRunButton.setOnClickListener { showRunChoices() }
        binding.logsDetailsButton.setOnClickListener {
            detailsExpanded = !detailsExpanded
            render()
        }
        refresh(preserveSelection = true)
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.let { window ->
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SELECTED_KEY, selectedKey)
        outState.putBoolean(STATE_DETAILS_EXPANDED, detailsExpanded)
    }

    private fun onMenuItem(itemId: Int): Boolean = when (itemId) {
        R.id.sync_logs_refresh -> {
            refresh(preserveSelection = true)
            true
        }
        R.id.sync_logs_copy_run -> {
            selectedRun()?.let { copyLogs(SyncLogFormatter.formatAll(requireContext(), it.entries.asReversed())) }
            true
        }
        R.id.sync_logs_copy_all -> {
            copyAllLogs()
            true
        }
        R.id.sync_logs_clear -> {
            confirmClearAll()
            true
        }
        else -> false
    }

    private fun refresh(preserveSelection: Boolean) {
        if (isLoading || view == null) return
        val oldKey = if (preserveSelection) selectedKey else null
        val oldPosition = (binding.logsList.layoutManager as? LinearLayoutManager)?.findFirstVisibleItemPosition()
            ?: RecyclerView.NO_POSITION
        val oldOffset = if (oldPosition != RecyclerView.NO_POSITION) {
            (binding.logsList.layoutManager as LinearLayoutManager).findViewByPosition(oldPosition)?.top ?: 0
        } else 0
        isLoading = true
        binding.logsRunButton.isEnabled = false
        binding.logsDetailsButton.isEnabled = false
        binding.logsToolbar.menu.findItem(R.id.sync_logs_refresh)?.isEnabled = false
        binding.logsToolbar.menu.findItem(R.id.sync_logs_copy_run)?.isEnabled = false
        binding.logsToolbar.menu.findItem(R.id.sync_logs_copy_all)?.isEnabled = false
        binding.logsToolbar.menu.findItem(R.id.sync_logs_clear)?.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch {
            val logs = withContext(Dispatchers.IO) {
                runCatching {
                    SyncManager.flushLogs(taskId)
                    SyncManager.logs(taskId)
                }.getOrDefault(emptyList())
            }
            if (view == null) return@launch
            val previousSelection = selectedKey
            rawLogs = logs
            runs = SyncLogHistory.group(logs)
            selectedKey = runs.firstOrNull { it.key == oldKey }?.key ?: runs.firstOrNull()?.key
            if (selectedKey != previousSelection) detailsExpanded = false
            isLoading = false
            render()
            if (selectedKey == oldKey && oldPosition != RecyclerView.NO_POSITION) {
                binding.logsList.post {
                    (binding.logsList.layoutManager as? LinearLayoutManager)
                        ?.scrollToPositionWithOffset(oldPosition.coerceAtMost(adapter.itemCount - 1).coerceAtLeast(0), oldOffset)
                }
            }
        }
    }

    private fun render() {
        val menu = binding.logsToolbar.menu
        menu.findItem(R.id.sync_logs_refresh)?.isEnabled = !isLoading
        menu.findItem(R.id.sync_logs_copy_run)?.isEnabled = selectedRun() != null && !isLoading
        menu.findItem(R.id.sync_logs_copy_all)?.isEnabled = rawLogs.isNotEmpty() && !isLoading
        menu.findItem(R.id.sync_logs_clear)?.isEnabled = rawLogs.isNotEmpty() && !isLoading

        val run = selectedRun()
        if (run == null) {
            binding.logsRunButton.setText(R.string.sync_logs_no_runs)
            binding.logsRunButton.isEnabled = false
            binding.logsSeverityIcon.isVisible = false
            binding.logsSeverityText.setText(R.string.sync_logs_no_completion)
            binding.logsSummaryText.setText(R.string.sync_logs_empty)
            binding.logsRetentionText.setText(R.string.sync_logs_retention_note)
            binding.logsDetailsButton.isVisible = false
            adapter.submitList(emptyList())
            binding.logsEmptyText.setText(R.string.sync_logs_empty)
            binding.logsEmptyText.isVisible = true
            return
        }

        binding.logsRunButton.isEnabled = runs.isNotEmpty()
        val descriptor = runDescriptor(run)
        binding.logsRunButton.text = runChoiceLabel(run, descriptor)

        val issues = run.entries.filter {
            it != run.terminal && SyncLogHistory.severity(it) != SyncLogSeverity.INFO
        }
        val allEvents = run.entries
        val visibleEvents = if (detailsExpanded) allEvents else issues
        val summarySeverity = run.terminal?.let(SyncLogHistory::severity)
            ?: issues.lastOrNull()?.let(SyncLogHistory::severity)
            ?: run.entries.lastOrNull()?.let(SyncLogHistory::severity)
            ?: SyncLogSeverity.INFO
        SyncLogSeverityPresentation.bind(binding.logsSeverityIcon, binding.logsSeverityText, summarySeverity)

        val summary = buildString {
            val outcome = run.terminal
            if (outcome != null) {
                append(SyncLogFormatter.formatEventContent(requireContext(), outcome))
            } else {
                append(getString(R.string.sync_logs_no_completion))
                append(run.entries.lastOrNull()?.let {
                    append('\n')
                    SyncLogFormatter.formatEventContent(requireContext(), it)
                }.orEmpty())
                if (run.entries.none { it.event == "STARTED" || it.event == "RUN_STARTED" }) {
                    append('\n')
                    append(getString(R.string.sync_logs_partial_note))
                }
            }
        }
        binding.logsSummaryText.text = summary
        binding.logsRetentionText.setText(R.string.sync_logs_retention_note)
        val hiddenCount = allEvents.size - issues.size
        binding.logsDetailsButton.isVisible = hiddenCount > 0
        binding.logsDetailsButton.isEnabled = hiddenCount > 0
        binding.logsDetailsButton.text = getString(
            if (detailsExpanded) R.string.sync_logs_hide_events else R.string.sync_logs_show_events,
            hiddenCount
        )
        binding.logsDetailsButton.isSelected = detailsExpanded
        ViewCompat.setStateDescription(binding.logsDetailsButton,
            getString(if (detailsExpanded) R.string.sync_logs_events_expanded
                else R.string.sync_logs_events_collapsed))
        adapter.submitList(visibleEvents)
        val showEmpty = visibleEvents.isEmpty()
        binding.logsEmptyText.text = when {
            detailsExpanded || run.entries.isEmpty() -> getString(R.string.sync_logs_empty)
            else -> getString(R.string.sync_logs_no_additional_issues)
        }
        binding.logsEmptyText.isVisible = showEmpty
    }

    private fun showRunChoices() {
        if (runs.isEmpty()) return
        val selectedIndex = runs.indexOfFirst { it.key == selectedKey }.coerceAtLeast(0)
        val labels = runs.map { runChoiceLabel(it, runDescriptor(it)) }.toTypedArray()
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_logs_severity_dialog_title)
            .setSingleChoiceItems(labels, selectedIndex) { dialog, which ->
                val newKey = runs.getOrNull(which)?.key ?: return@setSingleChoiceItems
                dialog.dismiss()
                if (newKey != selectedKey) {
                    selectedKey = newKey
                    detailsExpanded = false
                    render()
                    binding.logsList.scrollToPosition(0)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithLifecycle(viewLifecycleOwner)
    }

    private data class RunDescriptor(
        val date: String,
        val triggerAndMode: String,
        val outcome: String
    )

    private fun runDescriptor(run: SyncLogRun): RunDescriptor {
        val start = run.entries.firstOrNull { it.event == "STARTED" || it.event == "RUN_STARTED" }
        val dateEvent = run.terminal ?: start ?: run.entries.first()
        val metadata = (start ?: run.entries.first()).let { SyncLogData.parse(it.details) }
        val trigger = (metadata?.opt("trigger") as? String)?.let {
            getString(if (it == "manual") R.string.sync_log_manual else R.string.sync_log_scheduled)
        }
        val mode = (metadata?.opt("mode") as? String)?.let {
            getString(if (it == SyncMode.TWO_WAY.name) R.string.sync_mode_two_way else R.string.sync_mode_one_way)
        }
        val descriptor = listOfNotNull(trigger, mode).joinToString(" · ")
            .ifBlank { getString(R.string.sync_logs_other_activity) }
        return RunDescriptor(
            date = DateFormat.getDateTimeInstance().format(Date(dateEvent.timeMillis)),
            triggerAndMode = descriptor,
            outcome = run.terminal?.let {
                SyncLogFormatter.formatEventContent(requireContext(), it).lineSequence().first()
            } ?: getString(R.string.sync_logs_no_completion)
        )
    }

    private fun runChoiceLabel(run: SyncLogRun, descriptor: RunDescriptor): String =
        if (run.runId != null) getString(R.string.sync_logs_run_choice_named,
            run.runId, descriptor.triggerAndMode, descriptor.date, descriptor.outcome)
        else getString(R.string.sync_logs_run_choice_other,
            descriptor.date, descriptor.triggerAndMode, descriptor.outcome)

    private fun selectedRun(): SyncLogRun? = runs.firstOrNull { it.key == selectedKey }

    private fun copyAllLogs() {
        if (rawLogs.isEmpty()) return
        copyLogs(SyncLogFormatter.formatAll(requireContext(), rawLogs))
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

    private fun confirmClearAll() {
        if (rawLogs.isEmpty()) return
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sync_logs_clear_all_title)
            .setMessage(R.string.sync_logs_clear_all_message)
            .setPositiveButton(R.string.sync_logs_clear_all) { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    isLoading = true
                    setControlsEnabled(false)
                    try {
                        withContext(Dispatchers.IO) { SyncManager.clearLogs(taskId) }
                    } catch (exception: Exception) {
                        if (exception is kotlinx.coroutines.CancellationException) throw exception
                        showToast(R.string.sync_task_setting_save_failed)
                    } finally {
                        isLoading = false
                        refresh(preserveSelection = false)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .showWithLifecycle(viewLifecycleOwner)
    }

    private fun setControlsEnabled(enabled: Boolean) {
        binding.logsRunButton.isEnabled = enabled && runs.isNotEmpty()
        binding.logsDetailsButton.isEnabled = enabled && binding.logsDetailsButton.isVisible
        binding.logsToolbar.menu.findItem(R.id.sync_logs_refresh)?.isEnabled = enabled
        binding.logsToolbar.menu.findItem(R.id.sync_logs_copy_run)?.isEnabled = enabled && selectedRun() != null
        binding.logsToolbar.menu.findItem(R.id.sync_logs_copy_all)?.isEnabled = enabled && rawLogs.isNotEmpty()
        binding.logsToolbar.menu.findItem(R.id.sync_logs_clear)?.isEnabled = enabled && rawLogs.isNotEmpty()
    }

    private class EventAdapter : RecyclerView.Adapter<EventHolder>() {
        private var events: List<SyncLog> = emptyList()

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): EventHolder = EventHolder(
            SyncLogEventItemBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        )

        override fun getItemCount(): Int = events.size

        override fun onBindViewHolder(holder: EventHolder, position: Int) = holder.bind(events[position])

        fun submitList(newEvents: List<SyncLog>) {
            events = newEvents.toList()
            notifyDataSetChanged()
        }
    }

    private class EventHolder(private val binding: SyncLogEventItemBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(log: SyncLog) {
            val context = binding.root.context
            val severity = SyncLogHistory.severity(log)
            SyncLogSeverityPresentation.bind(binding.logSeverityIcon, binding.logSeverityText, severity)
            binding.logBodyText.text = SyncLogFormatter.formatEvent(context, log)
        }
    }

    private object SyncLogSeverityPresentation {
        fun bind(icon: ImageView, label: TextView, severity: SyncLogSeverity) {
            val labelId = when (severity) {
                SyncLogSeverity.INFO -> R.string.sync_logs_severity_info
                SyncLogSeverity.SUCCESS -> R.string.sync_logs_severity_success
                SyncLogSeverity.WARNING -> R.string.sync_logs_severity_warning
                SyncLogSeverity.ERROR -> R.string.sync_logs_severity_error
            }
            val drawableId = when (severity) {
                SyncLogSeverity.INFO -> R.drawable.sync_status_idle_24
                SyncLogSeverity.SUCCESS -> R.drawable.sync_status_success_24
                SyncLogSeverity.WARNING -> R.drawable.sync_status_attention_24
                SyncLogSeverity.ERROR -> R.drawable.sync_status_error_24
            }
            val color = when (severity) {
                SyncLogSeverity.INFO -> MaterialColors.getColor(
                    label, com.google.android.material.R.attr.colorOnSurfaceVariant,
                    MaterialColors.getColor(label, com.google.android.material.R.attr.colorOnSurface)
                )
                SyncLogSeverity.WARNING -> MaterialColors.getColor(
                    label, com.google.android.material.R.attr.colorTertiary,
                    MaterialColors.getColor(label, com.google.android.material.R.attr.colorSecondary)
                )
                SyncLogSeverity.SUCCESS -> MaterialColors.getColor(label, androidx.appcompat.R.attr.colorPrimary)
                SyncLogSeverity.ERROR -> MaterialColors.getColor(label, androidx.appcompat.R.attr.colorError)
            }
            label.setText(labelId)
            label.setTextColor(color)
            icon.setImageResource(drawableId)
            icon.setColorFilter(color)
        }
    }

    companion object {
        const val TAG = "sync.logs"
        private const val ARG_TASK_ID = "sync.taskId"
        private const val STATE_SELECTED_KEY = "sync.logs.selectedKey"
        private const val STATE_DETAILS_EXPANDED = "sync.logs.detailsExpanded"
        private const val MAX_LOG_COPY_CHARACTERS = 100_000

        fun newInstance(taskId: String) = SyncLogsDialogFragment().apply {
            arguments = Bundle().apply { putString(ARG_TASK_ID, taskId) }
        }

        fun show(fragment: Fragment, taskId: String) {
            val manager = fragment.childFragmentManager
            if (manager.isStateSaved || manager.findFragmentByTag(TAG) != null) return
            val dialog = newInstance(taskId)
            dialog.showNow(manager, TAG)
        }
    }
}
