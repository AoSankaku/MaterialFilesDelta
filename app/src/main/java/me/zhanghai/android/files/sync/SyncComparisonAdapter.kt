/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.content.Context
import android.graphics.Typeface
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.radiobutton.MaterialRadioButton
import me.zhanghai.android.files.R
import me.zhanghai.android.files.databinding.SyncResolutionHeaderBinding
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.guessFromPath
import me.zhanghai.android.files.file.isAudio
import me.zhanghai.android.files.file.isImage
import me.zhanghai.android.files.file.isVideo

internal class SyncComparisonAdapter(
    private val onChoose: (String, SyncSide) -> Unit,
    private val onChooseFolder: (String, SyncSide) -> Unit,
    private val onMirror: (SyncSide?) -> Unit,
    private val onExpand: (String) -> Unit,
    private val onOpen: (SyncSide, String, SyncEntry?) -> Unit,
    private val onInspect: (SyncSide, String) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    private sealed interface Row {
        data object Header : Row
        data class Folder(val path: String) : Row
        data class Entry(val path: String, val unit: String? = null) : Row
    }
    private var rows: List<Row> = emptyList()
    private lateinit var presentation: SyncComparisonPresentation
    private lateinit var selection: SyncResolutionSelection
    private var expanded: Set<String> = emptySet()
    private var enabled = false
    private var leftRoot = ""
    private var rightRoot = ""
    private var rowsMirrorSide: SyncSide? = null
    private var inspections: Map<SyncInspectionKey, SyncInspectionState> = emptyMap()
    private var activeInspection: SyncInspectionKey? = null

    fun show(
        presentation: SyncComparisonPresentation, selection: SyncResolutionSelection,
        expanded: Set<String>, enabled: Boolean, leftRoot: String, rightRoot: String,
        inspections: Map<SyncInspectionKey, SyncInspectionState>, activeInspection: SyncInspectionKey?
    ) {
        val rebuildRows = !::presentation.isInitialized || this.presentation !== presentation ||
            rowsMirrorSide != selection.mirrorSide || this.expanded != expanded
        this.presentation = presentation
        this.selection = selection
        this.expanded = expanded.toSet()
        this.enabled = enabled
        this.leftRoot = leftRoot
        this.rightRoot = rightRoot
        this.inspections = inspections.toMap()
        this.activeInspection = activeInspection
        if (rebuildRows) rows = buildList {
            add(Row.Header)
            if (selection.mirrorSide != null) {
                presentation.differingPaths.forEach { add(Row.Entry(it)) }
            } else {
                val shownFolders = mutableSetOf<String>()
                selection.roots.forEach { path ->
                    val ancestors = mutableListOf<String>()
                    var parent = path.substringBeforeLast('/', "")
                    while (parent.isNotEmpty()) {
                        ancestors += parent
                        parent = parent.substringBeforeLast('/', "")
                    }
                    ancestors.asReversed().forEach { if (shownFolders.add(it)) add(Row.Folder(it)) }
                    add(Row.Entry(path, path))
                    if (path in expanded) {
                        presentation.differencesUnder(path).forEach { add(Row.Entry(it, path)) }
                    }
                }
            }
        }
        rowsMirrorSide = selection.mirrorSide
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = rows.size
    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        Row.Header -> 0
        is Row.Folder -> 1
        is Row.Entry -> 2
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
        when (viewType) {
            0 -> HeaderHolder(SyncResolutionHeaderBinding.inflate(LayoutInflater.from(parent.context), parent, false))
            1 -> FolderHolder(parent.context)
            else -> EntryHolder(parent.context)
        }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            Row.Header -> bindHeader((holder as HeaderHolder).binding)
            is Row.Folder -> (holder as FolderHolder).bind(row.path)
            is Row.Entry -> (holder as EntryHolder).bind(row)
        }
    }

    private fun bindHeader(binding: SyncResolutionHeaderBinding) {
        binding.leftRootText.text = leftRoot
        binding.rightRootText.text = rightRoot
        binding.openLeftRootButton.setOnClickListener { onOpen(SyncSide.LEFT, "", SyncEntry(true)) }
        binding.openRightRootButton.setOnClickListener { onOpen(SyncSide.RIGHT, "", SyncEntry(true)) }
        binding.openLeftRootButton.contentDescription = binding.root.context.getString(
            R.string.sync_resolution_open_description, sideName(binding.root.context, SyncSide.LEFT), leftRoot
        )
        binding.openRightRootButton.contentDescription = binding.root.context.getString(
            R.string.sync_resolution_open_description, sideName(binding.root.context, SyncSide.RIGHT), rightRoot
        )
        binding.resolutionModeGroup.setOnCheckedChangeListener(null)
        binding.resolutionModeGroup.check(when (selection.mirrorSide) {
            null -> R.id.individualRadio
            SyncSide.LEFT -> R.id.mirrorLeftRadio
            SyncSide.RIGHT -> R.id.mirrorRightRadio
        })
        binding.resolutionModeGroup.setOnCheckedChangeListener { _, id ->
            onMirror(when (id) {
                R.id.mirrorLeftRadio -> SyncSide.LEFT
                R.id.mirrorRightRadio -> SyncSide.RIGHT
                else -> null
            })
        }
        binding.individualRadio.isEnabled = enabled
        binding.mirrorLeftRadio.isEnabled = enabled
        binding.mirrorRightRadio.isEnabled = enabled
        binding.bulkChoices.isVisible = selection.mirrorSide == null
        binding.methodHelpText.setText(if (selection.mirrorSide == null)
            R.string.sync_resolution_individual_help else R.string.sync_resolution_mirror_help)
        binding.useAllLeftButton.isEnabled = enabled
        binding.useAllRightButton.isEnabled = enabled
        binding.useAllLeftButton.setOnClickListener { onChooseFolder("", SyncSide.LEFT) }
        binding.useAllRightButton.setOnClickListener { onChooseFolder("", SyncSide.RIGHT) }
    }

    private class HeaderHolder(val binding: SyncResolutionHeaderBinding) : RecyclerView.ViewHolder(binding.root)

    private inner class FolderHolder(context: Context) : RecyclerView.ViewHolder(column(context).apply {
        setPadding(dp(context, 4), dp(context, 16), dp(context, 4), dp(context, 4))
    }) {
        private val container = itemView as LinearLayout
        private val pathText = text(context, android.R.style.TextAppearance_Material_Subhead)
        private val buttons = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        private val leftButton = button(context, R.string.sync_resolution_group_left)
        private val rightButton = button(context, R.string.sync_resolution_group_right)
        init {
            container.addView(pathText)
            buttons.addView(leftButton, weight())
            buttons.addView(rightButton, weight())
            container.addView(buttons)
        }
        fun bind(path: String) {
            pathText.text = path
            leftButton.isEnabled = enabled
            rightButton.isEnabled = enabled
            leftButton.contentDescription = itemView.context.getString(
                R.string.sync_resolution_choose_description, sideName(itemView.context, SyncSide.LEFT), path
            )
            rightButton.contentDescription = itemView.context.getString(
                R.string.sync_resolution_choose_description, sideName(itemView.context, SyncSide.RIGHT), path
            )
            leftButton.setOnClickListener { onChooseFolder(path, SyncSide.LEFT) }
            rightButton.setOnClickListener { onChooseFolder(path, SyncSide.RIGHT) }
        }
    }

    private inner class EntryHolder(context: Context) : RecyclerView.ViewHolder(MaterialCardView(context).apply {
        layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = dp(context, 8) }
    }) {
        private val container = column(context).apply { setPadding(dp(context, 12), dp(context, 12), dp(context, 12), dp(context, 8)) }
        private val pathText = text(context, android.R.style.TextAppearance_Material_Subhead).apply { setTextIsSelectable(true) }
        private val differenceText = text(context)
        private val leftDetails = text(context)
        private val rightDetails = text(context)
        private val leftHash = hashText(context)
        private val rightHash = hashText(context)
        private val leftInspection = text(context)
        private val rightInspection = text(context)
        private val openLeft = button(context, R.string.sync_resolution_view_content)
        private val openRight = button(context, R.string.sync_resolution_view_content)
        private val inspectLeft = button(context, R.string.sync_resolution_inspect)
        private val inspectRight = button(context, R.string.sync_resolution_inspect)
        private val choices = RadioGroup(context).apply { orientation = RadioGroup.HORIZONTAL }
        private val keepLeft = MaterialRadioButton(context).apply {
            id = View.generateViewId(); setText(R.string.sync_resolution_use_left); minHeight = dp(context, 48)
        }
        private val keepRight = MaterialRadioButton(context).apply {
            id = View.generateViewId(); setText(R.string.sync_resolution_use_right); minHeight = dp(context, 48)
        }
        private val outcomeText = text(context)
        private val expandButton = button(context, R.string.sync_resolution_hide_children)
        init {
            (itemView as MaterialCardView).addView(container)
            container.addView(pathText)
            container.addView(differenceText)
            val sides = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(context, 8), 0, dp(context, 4))
            }
            listOf(SyncSide.LEFT, SyncSide.RIGHT).forEach { side ->
                    val isLeft = side == SyncSide.LEFT
                    val sideColumn = column(context).apply { setPadding(dp(context, 2), 0, dp(context, 2), 0) }
                    sideColumn.addView(text(context, android.R.style.TextAppearance_Material_Subhead).apply { text = sideName(context, side) })
                    sideColumn.addView(if (isLeft) leftDetails else rightDetails)
                    sideColumn.addView(if (isLeft) leftHash else rightHash)
                    sideColumn.addView(if (isLeft) openLeft else openRight)
                    sideColumn.addView(if (isLeft) leftInspection else rightInspection)
                    sideColumn.addView(if (isLeft) inspectLeft else inspectRight)
                    sides.addView(sideColumn, weight())
                }
            container.addView(sides)
            choices.addView(keepLeft, RadioGroup.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            choices.addView(keepRight, RadioGroup.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            container.addView(choices)
            container.addView(outcomeText)
            container.addView(expandButton)
        }

        fun bind(row: Row.Entry) {
            val context = itemView.context
            val left = presentation.comparison.left[row.path]
            val right = presentation.comparison.right[row.path]
            pathText.text = row.path
            differenceText.setText(differenceLabel(left, right))
            leftDetails.text = details(row.path, SyncSide.LEFT)
            rightDetails.text = details(row.path, SyncSide.RIGHT)
            bindOpen(openLeft, row.path, SyncSide.LEFT, left)
            bindOpen(openRight, row.path, SyncSide.RIGHT, right)
            bindHash(leftHash, left)
            bindHash(rightHash, right)
            bindInspection(leftInspection, inspectLeft, row.path, SyncSide.LEFT, left)
            bindInspection(rightInspection, inspectRight, row.path, SyncSide.RIGHT, right)
            val isUnit = row.unit == row.path && selection.mirrorSide == null
            choices.isVisible = isUnit
            choices.setOnCheckedChangeListener(null)
            val selected = selection.mirrorSide ?: row.unit?.let { selection.choices[it] }
            when (selected) {
                SyncSide.LEFT -> choices.check(keepLeft.id)
                SyncSide.RIGHT -> choices.check(keepRight.id)
                null -> choices.clearCheck()
            }
            keepLeft.isEnabled = enabled
            keepRight.isEnabled = enabled
            keepLeft.contentDescription = context.getString(R.string.sync_resolution_choose_description, sideName(context, SyncSide.LEFT), row.path)
            keepRight.contentDescription = context.getString(R.string.sync_resolution_choose_description, sideName(context, SyncSide.RIGHT), row.path)
            choices.setOnCheckedChangeListener { _, id ->
                if (isUnit) onChoose(row.path, if (id == keepLeft.id) SyncSide.LEFT else SyncSide.RIGHT)
            }
            outcomeText.isVisible = selected != null
            if (selected != null) {
                val target = if (selected == SyncSide.LEFT) SyncSide.RIGHT else SyncSide.LEFT
                val chosenEntry = if (selected == SyncSide.LEFT) left else right
                outcomeText.text = when {
                    chosenEntry == null -> context.getString(R.string.sync_resolution_delete_result, sideName(context, target))
                    left?.directory == true || right?.directory == true -> context.getString(
                        R.string.sync_resolution_subtree_result, sideName(context, selected), sideName(context, target))
                    else -> context.getString(R.string.sync_resolution_apply_direction, sideName(context, selected), sideName(context, target))
                }
            }
            val childCount = if (isUnit) presentation.differencesUnder(row.path).size else 0
            expandButton.isVisible = childCount > 0
            expandButton.text = if (row.path in expanded) context.getString(R.string.sync_resolution_hide_children)
                else context.getString(R.string.sync_resolution_show_children, childCount)
            expandButton.setOnClickListener { onExpand(row.path) }
        }

        private fun bindOpen(button: MaterialButton, path: String, side: SyncSide, entry: SyncEntry?) {
            button.isVisible = entry != null
            button.setText(if (entry?.directory == true) R.string.sync_resolution_open_folder else R.string.sync_resolution_view_content)
            button.contentDescription = itemView.context.getString(R.string.sync_resolution_open_description, sideName(itemView.context, side), path)
            button.setOnClickListener { onOpen(side, path, entry) }
        }

        private fun bindHash(view: TextView, entry: SyncEntry?) {
            view.isVisible = entry != null && !entry.directory
            view.text = itemView.context.getString(R.string.sync_resolution_sha256,
                entry?.digest?.takeIf { it.isNotEmpty() } ?: itemView.context.getString(R.string.sync_resolution_hash_unavailable))
        }

        private fun bindInspection(view: TextView, button: MaterialButton, path: String, side: SyncSide, entry: SyncEntry?) {
            val mime = MimeType.guessFromPath(path)
            val inspectable = entry != null && !entry.directory && (mime.isImage || mime.isAudio || mime.isVideo)
            view.isVisible = inspectable
            button.isVisible = inspectable
            if (!inspectable) return
            val context = itemView.context
            val key = SyncInspectionKey(side, path)
            val state = inspections[key]
            val running = key == activeInspection
            button.isEnabled = enabled && (activeInspection == null || running)
            button.setText(if (running) R.string.sync_resolution_inspect_cancel else R.string.sync_resolution_inspect)
            button.contentDescription = context.getString(R.string.sync_resolution_inspect_description, sideName(context, side), path)
            button.setOnClickListener { onInspect(side, path) }
            view.text = if (running) {
                if ((state?.bytesRead ?: 0) < entry!!.size) context.getString(R.string.sync_resolution_inspect_reading,
                    Formatter.formatFileSize(context, state?.bytesRead ?: 0), Formatter.formatFileSize(context, entry.size))
                else context.getString(R.string.sync_resolution_inspect_decoding)
            } else {
                val result = state?.result
                val label = context.getString(inspectionLabel(result?.status))
                if (result?.status == SyncMediaInspectionStatus.CHANGED && result.actualDigest != null) {
                    "$label\n${context.getString(R.string.sync_resolution_current_sha256, result.actualDigest)}"
                } else label
            }
        }

        private fun details(path: String, side: SyncSide): String {
            val context = itemView.context
            val entry = presentation.snapshot(side)[path]
            val previous = presentation.comparison.baseline[path]
            val description = when {
                entry == null -> context.getString(R.string.sync_resolution_missing)
                entry.directory -> presentation.folderSize(path, side).let {
                    context.getString(R.string.sync_resolution_folder, it.files, Formatter.formatFileSize(context, it.bytes))
                }
                else -> context.getString(R.string.sync_resolution_file, Formatter.formatFileSize(context, entry.size))
            }
            val change = if (entry?.directory == true && entry == previous &&
                presentation.hasChangedChildren(path, side)) R.string.sync_resolution_changed
                else changeLabel(entry, previous)
            return "$description\n${context.getString(change)}"
        }
    }

    companion object {
        internal fun inspectionLabel(status: SyncMediaInspectionStatus?): Int = when (status) {
            null -> R.string.sync_resolution_inspect_not_checked
            SyncMediaInspectionStatus.SAMPLE_OK -> R.string.sync_resolution_inspect_sample_ok
            SyncMediaInspectionStatus.CORRUPTION_DETECTED -> R.string.sync_resolution_inspect_corrupt
            SyncMediaInspectionStatus.DECODE_FAILED -> R.string.sync_resolution_inspect_decode_failed
            SyncMediaInspectionStatus.UNREADABLE -> R.string.sync_resolution_inspect_unreadable
            SyncMediaInspectionStatus.CHANGED -> R.string.sync_resolution_inspect_changed
            SyncMediaInspectionStatus.UNSUPPORTED -> R.string.sync_resolution_inspect_unsupported
            SyncMediaInspectionStatus.TIMEOUT -> R.string.sync_resolution_inspect_timeout
        }
        internal fun differenceLabel(left: SyncEntry?, right: SyncEntry?): Int = when {
            left == null -> R.string.sync_resolution_right_only
            right == null -> R.string.sync_resolution_left_only
            left.directory != right.directory -> R.string.sync_resolution_type_differs
            left.directory -> R.string.sync_resolution_folder_differs
            left.size == right.size -> R.string.sync_resolution_same_size_differs
            else -> R.string.sync_resolution_content_differs
        }
        internal fun changeLabel(entry: SyncEntry?, previous: SyncEntry?): Int = when {
            previous?.isUnknownHistory == true -> R.string.sync_history_needs_review
            previous == null && entry == null -> R.string.sync_resolution_no_baseline
            previous == null -> R.string.sync_resolution_added
            entry == null -> R.string.sync_resolution_deleted
            entry.directory != previous.directory -> R.string.sync_resolution_type_changed
            entry == previous -> R.string.sync_resolution_unchanged
            else -> R.string.sync_resolution_changed
        }
        internal fun sideName(context: Context, side: SyncSide): String = context.getString(
            if (side == SyncSide.LEFT) R.string.sync_side_left else R.string.sync_side_right)
        private fun dp(context: Context, value: Int): Int = (context.resources.displayMetrics.density * value).toInt()
        private fun column(context: Context): LinearLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        private fun text(context: Context, appearance: Int = android.R.style.TextAppearance_Material_Body1): TextView =
            TextView(context).apply { setTextAppearance(context, appearance) }
        private fun hashText(context: Context): TextView = text(context).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextIsSelectable(true)
            setPadding(0, dp(context, 8), 0, dp(context, 4))
        }
        private fun button(context: Context, label: Int): MaterialButton =
            (LayoutInflater.from(context).inflate(R.layout.sync_resolution_text_button, null) as MaterialButton)
                .apply { setText(label) }
        private fun weight() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
}
