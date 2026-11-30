/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import me.zhanghai.android.files.R
import me.zhanghai.android.files.cryptomator.isCryptomatorContentPath
import me.zhanghai.android.files.databinding.BatchRenameDialogBinding
import me.zhanghai.android.files.databinding.BatchRenamePreviewItemBinding
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.provider.common.creationTimeOrNull
import me.zhanghai.android.files.provider.common.lastModifiedTimeOrNull
import me.zhanghai.android.files.util.ParcelableArgs
import me.zhanghai.android.files.util.args
import me.zhanghai.android.files.util.putArgs
import me.zhanghai.android.files.util.show

class BatchRenameDialogFragment : AppCompatDialogFragment() {
    private val args by args<Args>()
    private val listener: Listener
        get() = requireParentFragment() as Listener

    private lateinit var binding: BatchRenameDialogBinding
    private lateinit var orderedFiles: FileItemSet
    private lateinit var previewAdapter: PreviewAdapter
    private var currentPreviews: List<BatchRenamePreview> = emptyList()
    private var currentPreviewOrder: List<FileItem> = emptyList()
    private var previewJob: Job? = null
    private var previewGeneration = 0
    private var isPreviewCurrent = false

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        orderedFiles = savedInstanceState?.getParcelable(STATE_ORDERED_FILES)
            ?: FileItemSet().apply { addAll(args.files) }
        binding = BatchRenameDialogBinding.inflate(LayoutInflater.from(requireContext()))
        previewAdapter = PreviewAdapter { file, delta -> moveFile(file, delta) }
        binding.previewList.adapter = previewAdapter

        val dialog = MaterialAlertDialogBuilder(requireContext(), theme)
            .setTitle(R.string.batch_rename_title)
            .setView(binding.root)
            .setPositiveButton(R.string.rename, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        if (isHostSecure() || hasCryptomatorContentPaths()) {
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        binding.previewList.layoutManager = LinearLayoutManager(requireContext())
        restoreInputs(savedInstanceState)
        bindControls()
        updateModeVisibility()
        updatePreview()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { applyRename() }
            updatePreview()
        }
        return dialog
    }

    override fun onStart() {
        super.onStart()
        if (isHostSecure() || hasCryptomatorContentPaths()) {
            dialog?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        updatePreview()
    }

    override fun onStop() {
        previewJob?.cancel()
        ++previewGeneration
        isPreviewCurrent = false
        super.onStop()
    }

    private fun isHostSecure(): Boolean =
        ((activity?.window?.attributes?.flags ?: 0) and WindowManager.LayoutParams.FLAG_SECURE) != 0

    private fun hasCryptomatorContentPaths(): Boolean = orderedFiles.any {
        it.path.isCryptomatorContentPath
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (this::binding.isInitialized && this::orderedFiles.isInitialized) {
            outState.putParcelable(STATE_ORDERED_FILES, orderedFiles)
            outState.putString(STATE_SEARCH, binding.searchEdit.text?.toString().orEmpty())
            outState.putString(STATE_REPLACEMENT, binding.replacementEdit.text?.toString().orEmpty())
            outState.putString(STATE_TEMPLATE, binding.templateEdit.text?.toString().orEmpty())
            outState.putString(STATE_COUNTER_START, binding.counterStartEdit.text?.toString().orEmpty())
            outState.putString(STATE_COUNTER_INCREMENT,
                binding.counterIncrementEdit.text?.toString().orEmpty())
            outState.putString(STATE_COUNTER_PADDING,
                binding.counterPaddingEdit.text?.toString().orEmpty())
            outState.putInt(STATE_MODE, binding.modeGroup.checkedRadioButtonId)
            outState.putBoolean(STATE_REGEX, binding.regexCheck.isChecked)
            outState.putBoolean(STATE_MATCH_CASE, binding.matchCaseCheck.isChecked)
            outState.putBoolean(STATE_MATCH_ALL, binding.matchAllCheck.isChecked)
            outState.putBoolean(STATE_KEEP_EXTENSION, binding.keepExtensionCheck.isChecked)
        }
        super.onSaveInstanceState(outState)
    }

    private fun restoreInputs(savedInstanceState: Bundle?) {
        binding.searchEdit.setText(savedInstanceState?.getString(STATE_SEARCH).orEmpty())
        binding.replacementEdit.setText(savedInstanceState?.getString(STATE_REPLACEMENT).orEmpty())
        binding.templateEdit.setText(
            savedInstanceState?.getString(STATE_TEMPLATE) ?: DEFAULT_TEMPLATE
        )
        binding.counterStartEdit.setText(
            savedInstanceState?.getString(STATE_COUNTER_START) ?: DEFAULT_COUNTER_START
        )
        binding.counterIncrementEdit.setText(
            savedInstanceState?.getString(STATE_COUNTER_INCREMENT) ?: DEFAULT_COUNTER_INCREMENT
        )
        binding.counterPaddingEdit.setText(
            savedInstanceState?.getString(STATE_COUNTER_PADDING) ?: DEFAULT_COUNTER_PADDING
        )
        binding.modeGroup.check(
            savedInstanceState?.getInt(STATE_MODE, R.id.replaceModeRadio)
                ?: R.id.replaceModeRadio
        )
        binding.regexCheck.isChecked = savedInstanceState?.getBoolean(STATE_REGEX) ?: false
        binding.matchCaseCheck.isChecked =
            savedInstanceState?.getBoolean(STATE_MATCH_CASE) ?: true
        binding.matchAllCheck.isChecked = savedInstanceState?.getBoolean(STATE_MATCH_ALL) ?: true
        binding.keepExtensionCheck.isChecked =
            savedInstanceState?.getBoolean(STATE_KEEP_EXTENSION) ?: true
    }

    private fun bindControls() {
        val textWatcher = {
            updateModeVisibility()
            updatePreview()
        }
        binding.searchEdit.addTextChangedListener(SimpleTextWatcher(textWatcher))
        binding.replacementEdit.addTextChangedListener(SimpleTextWatcher(textWatcher))
        binding.templateEdit.addTextChangedListener(SimpleTextWatcher(textWatcher))
        binding.counterStartEdit.addTextChangedListener(SimpleTextWatcher(textWatcher))
        binding.counterIncrementEdit.addTextChangedListener(SimpleTextWatcher(textWatcher))
        binding.counterPaddingEdit.addTextChangedListener(SimpleTextWatcher(textWatcher))
        binding.modeGroup.setOnCheckedChangeListener { _, _ ->
            updateModeVisibility()
            updatePreview()
        }
        binding.regexCheck.setOnCheckedChangeListener { _, _ ->
            updateModeVisibility()
            updatePreview()
        }
        binding.matchCaseCheck.setOnCheckedChangeListener { _, _ -> updatePreview() }
        binding.matchAllCheck.setOnCheckedChangeListener { _, _ -> updatePreview() }
        binding.keepExtensionCheck.setOnCheckedChangeListener { _, _ -> updatePreview() }
        binding.insertCounterButton.setOnClickListener { insertToken(COUNTER_TOKEN) }
        binding.insertNameButton.setOnClickListener { insertToken(NAME_TOKEN) }
        binding.insertDateButton.setOnClickListener { insertToken(DATE_TOKEN) }
        binding.insertTimeButton.setOnClickListener { insertToken(TIME_TOKEN) }
    }

    private fun updateModeVisibility() {
        val isReplaceMode = binding.modeGroup.checkedRadioButtonId == R.id.replaceModeRadio
        binding.replaceFields.isVisible = isReplaceMode
        binding.templateFields.isVisible = !isReplaceMode
        val replacement = if (isReplaceMode) {
            binding.replacementEdit.text?.toString().orEmpty()
        } else {
            binding.templateEdit.text?.toString().orEmpty()
        }
        binding.counterFields.isVisible = containsCounterToken(
            replacement, isReplaceMode && binding.regexCheck.isChecked
        )
    }

    private fun options(): BatchRenameOptions {
        val isReplaceMode = binding.modeGroup.checkedRadioButtonId == R.id.replaceModeRadio
        return BatchRenameOptions(
            mode = if (isReplaceMode) BatchRenameMode.REPLACE else BatchRenameMode.TEMPLATE,
            search = binding.searchEdit.text?.toString().orEmpty(),
            replacement = if (isReplaceMode) {
                binding.replacementEdit.text?.toString().orEmpty()
            } else {
                binding.templateEdit.text?.toString().orEmpty()
            },
            useRegex = isReplaceMode && binding.regexCheck.isChecked,
            matchCase = binding.matchCaseCheck.isChecked,
            matchAll = binding.matchAllCheck.isChecked,
            keepExtension = binding.keepExtensionCheck.isChecked,
            counterStart = binding.counterStartEdit.text?.toString().orEmpty(),
            counterIncrement = binding.counterIncrementEdit.text?.toString().orEmpty(),
            counterPadding = binding.counterPaddingEdit.text?.toString().orEmpty()
        )
    }

    private fun updatePreview(debounce: Boolean = true) {
        if (!this::binding.isInitialized || !this::previewAdapter.isInitialized) return
        val generation = ++previewGeneration
        previewJob?.cancel()
        val files = orderedFiles.toList()
        val batchItems = files.map { file ->
            BatchRenameItem(
                name = file.name,
                isDirectory = file.attributes.isDirectory,
                dateMillis = fileDateMillis(file)
            )
        }
        val renameOptions = options()
        val existingNames = listener.getBatchRenameExistingNames()
        isPreviewCurrent = false
        (dialog as? AlertDialog)?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
        clearCounterErrors()
        previewJob = lifecycleScope.launch {
            if (debounce) delay(PREVIEW_DEBOUNCE_MILLIS)
            val result = withContext(Dispatchers.Default) {
                try {
                    PreviewResult(
                        previewBatchRename(batchItems, renameOptions, existingNames), null
                    )
                } catch (exception: BatchRenameException) {
                    PreviewResult(
                        files.map { BatchRenamePreview(it.name, exception.error) }, exception.error
                    )
                }
            }
            if (generation != previewGeneration || !isAdded) return@launch
            currentPreviews = result.previews
            currentPreviewOrder = files
            isPreviewCurrent = true
            previewAdapter.submit(
                files.zip(result.previews).map { (file, preview) -> Row(file, preview) }
            )
            val hasCounterError = result.globalError in setOf(
                BatchRenameError.INVALID_COUNTER_START,
                BatchRenameError.INVALID_COUNTER_INCREMENT,
                BatchRenameError.INVALID_COUNTER_PADDING
            )
            binding.inputError.isVisible = result.globalError != null && !hasCounterError
            result.globalError?.let { binding.inputError.setText(it.toMessageRes()) }
            showCounterError(result.globalError)
            val hasRowError = result.previews.any { it.error != null }
            val hasChanges = files.zip(result.previews)
                .any { (file, preview) -> file.name != preview.name }
            (dialog as? AlertDialog)?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled =
                result.globalError == null && !hasRowError && hasChanges
        }
    }

    private fun moveFile(file: FileItem, delta: Int) {
        val items = orderedFiles.toMutableList()
        val from = items.indexOfFirst { it.path == file.path }
        val to = from + delta
        if (from !in items.indices || to !in items.indices) return
        val movedFile = items.removeAt(from)
        items.add(to, movedFile)
        orderedFiles = FileItemSet().apply { addAll(items) }
        updatePreview(debounce = false)
    }

    private fun insertToken(token: String) {
        val edit = if (binding.modeGroup.checkedRadioButtonId == R.id.replaceModeRadio) {
            binding.replacementEdit
        } else {
            binding.templateEdit
        }
        val start = minOf(edit.selectionStart, edit.selectionEnd).coerceAtLeast(0)
        val end = maxOf(edit.selectionStart, edit.selectionEnd).coerceAtLeast(start)
        edit.text?.replace(start, end, token)
        edit.setSelection(start + token.length)
        edit.requestFocus()
    }

    private fun applyRename() {
        if (!isPreviewCurrent || currentPreviewOrder != orderedFiles.toList() ||
            currentPreviews.size != orderedFiles.size || currentPreviews.any { it.error != null } ||
            currentPreviews.zip(orderedFiles).none { (preview, file) -> preview.name != file.name }
        ) return
        listener.renameFiles(orderedFiles.copyOrdered(), currentPreviews.map { it.name })
        dismiss()
    }

    private fun clearCounterErrors() {
        binding.counterStartLayout.error = null
        binding.counterIncrementLayout.error = null
        binding.counterPaddingLayout.error = null
    }

    private fun showCounterError(error: BatchRenameError?) {
        val (layout, message) = when (error) {
            BatchRenameError.INVALID_COUNTER_START ->
                binding.counterStartLayout to R.string.batch_rename_error_invalid_counter_start
            BatchRenameError.INVALID_COUNTER_INCREMENT ->
                binding.counterIncrementLayout to R.string.batch_rename_error_invalid_counter_increment
            BatchRenameError.INVALID_COUNTER_PADDING ->
                binding.counterPaddingLayout to R.string.batch_rename_error_invalid_counter_padding
            else -> null to null
        }
        if (layout != null && message != null) layout.error = getString(message)
    }

    private fun containsCounterToken(value: String, useGroups: Boolean): Boolean {
        var index = 0
        while (index < value.length) {
            if (useGroups && value[index] == '\\') {
                index += 2
                continue
            }
            if (value.startsWith("[[", index)) {
                index += 2
                continue
            }
            if (value.startsWith(COUNTER_TOKEN, index)) return true
            ++index
        }
        return false
    }

    private fun fileDateMillis(file: FileItem): Long? {
        val attributes = file.attributes
        return (attributes.creationTimeOrNull ?: attributes.lastModifiedTimeOrNull)?.toMillis()
    }

    private fun BatchRenameError.toMessageRes(): Int = when (this) {
        BatchRenameError.INVALID_REGEX -> R.string.batch_rename_error_invalid_regex
        BatchRenameError.INVALID_REPLACEMENT -> R.string.batch_rename_error_invalid_replacement
        BatchRenameError.INVALID_COUNTER -> R.string.batch_rename_error_invalid_counter
        BatchRenameError.INVALID_COUNTER_START -> R.string.batch_rename_error_invalid_counter
        BatchRenameError.INVALID_COUNTER_INCREMENT -> R.string.batch_rename_error_invalid_counter
        BatchRenameError.INVALID_COUNTER_PADDING -> R.string.batch_rename_error_invalid_counter
        BatchRenameError.INVALID_NAME -> R.string.batch_rename_error_invalid_name
        BatchRenameError.DUPLICATE_NAME -> R.string.batch_rename_error_duplicate_name
        BatchRenameError.NAME_EXISTS -> R.string.batch_rename_error_name_exists
        BatchRenameError.MISSING_FILE_DATE -> R.string.unknown
    }

    private data class Row(val file: FileItem, val preview: BatchRenamePreview)

    private data class PreviewResult(
        val previews: List<BatchRenamePreview>,
        val globalError: BatchRenameError?
    )

    private class PreviewAdapter(
        private val onMove: (file: FileItem, delta: Int) -> Unit
    ) : RecyclerView.Adapter<PreviewAdapter.ViewHolder>() {
        private var rows: List<Row> = emptyList()

        fun submit(rows: List<Row>) {
            this.rows = rows
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
            ViewHolder(
                BatchRenamePreviewItemBinding.inflate(
                    LayoutInflater.from(parent.context), parent, false
                )
            )

        override fun getItemCount(): Int = rows.size

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val row = rows[position]
            holder.binding.originalName.text = row.file.name
            holder.binding.previewName.text = row.preview.name
            holder.binding.previewError.isVisible = row.preview.error != null
            row.preview.error?.let {
                val errorText = holder.binding.previewError
                if (it == BatchRenameError.MISSING_FILE_DATE) {
                    val context = errorText.context
                    errorText.text = listOf(
                        context.getString(R.string.batch_rename_insert_date),
                        context.getString(R.string.unknown)
                    ).joinToString(context.getString(R.string.file_item_description_separator))
                } else {
                    errorText.setText(it.toMessageRes())
                }
            }
            holder.binding.moveUpButton.contentDescription = holder.binding.root.context.getString(
                R.string.batch_rename_move_up, row.file.name
            )
            holder.binding.moveDownButton.contentDescription =
                holder.binding.root.context.getString(R.string.batch_rename_move_down, row.file.name)
            holder.binding.moveUpButton.isEnabled = position > 0
            holder.binding.moveDownButton.isEnabled = position < rows.lastIndex
            holder.binding.moveUpButton.setOnClickListener { onMove(row.file, -1) }
            holder.binding.moveDownButton.setOnClickListener { onMove(row.file, 1) }
        }

        class ViewHolder(val binding: BatchRenamePreviewItemBinding) :
            RecyclerView.ViewHolder(binding.root)

        private fun BatchRenameError.toMessageRes(): Int = when (this) {
            BatchRenameError.INVALID_REGEX -> R.string.batch_rename_error_invalid_regex
            BatchRenameError.INVALID_REPLACEMENT -> R.string.batch_rename_error_invalid_replacement
            BatchRenameError.INVALID_COUNTER -> R.string.batch_rename_error_invalid_counter
            BatchRenameError.INVALID_COUNTER_START -> R.string.batch_rename_error_invalid_counter
            BatchRenameError.INVALID_COUNTER_INCREMENT -> R.string.batch_rename_error_invalid_counter
            BatchRenameError.INVALID_COUNTER_PADDING -> R.string.batch_rename_error_invalid_counter
            BatchRenameError.INVALID_NAME -> R.string.batch_rename_error_invalid_name
            BatchRenameError.DUPLICATE_NAME -> R.string.batch_rename_error_duplicate_name
            BatchRenameError.NAME_EXISTS -> R.string.batch_rename_error_name_exists
            BatchRenameError.MISSING_FILE_DATE -> R.string.unknown
        }
    }

    interface Listener {
        fun getBatchRenameExistingNames(): Set<String>
        fun renameFiles(files: FileItemSet, newNames: List<String>)
    }

    @Parcelize
    class Args(val files: FileItemSet) : ParcelableArgs

    companion object {
        private const val STATE_ORDERED_FILES = "ordered_files"
        private const val STATE_SEARCH = "search"
        private const val STATE_REPLACEMENT = "replacement"
        private const val STATE_TEMPLATE = "template"
        private const val STATE_COUNTER_START = "counter_start"
        private const val STATE_COUNTER_INCREMENT = "counter_increment"
        private const val STATE_COUNTER_PADDING = "counter_padding"
        private const val STATE_MODE = "mode"
        private const val STATE_REGEX = "regex"
        private const val STATE_MATCH_CASE = "match_case"
        private const val STATE_MATCH_ALL = "match_all"
        private const val STATE_KEEP_EXTENSION = "keep_extension"
        private const val PREVIEW_DEBOUNCE_MILLIS = 150L
        private const val DEFAULT_TEMPLATE = "File_[n]"
        private const val DEFAULT_COUNTER_START = "1"
        private const val DEFAULT_COUNTER_INCREMENT = "1"
        private const val DEFAULT_COUNTER_PADDING = "3"
        private const val COUNTER_TOKEN = "[n]"
        private const val NAME_TOKEN = "[name]"
        private const val DATE_TOKEN = "[date]"
        private const val TIME_TOKEN = "[time]"

        fun show(files: FileItemSet, fragment: Fragment) {
            BatchRenameDialogFragment().putArgs(Args(files.copyOrdered())).show(fragment)
        }
    }
}

private fun FileItemSet.copyOrdered(): FileItemSet = FileItemSet().apply { addAll(this@copyOrdered) }

private class SimpleTextWatcher(private val onChanged: () -> Unit) : android.text.TextWatcher {
    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = onChanged()
    override fun afterTextChanged(s: android.text.Editable?) = Unit
}
