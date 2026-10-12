/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.core.view.isVisible
import androidx.lifecycle.LifecycleOwner
import me.zhanghai.android.files.R
import me.zhanghai.android.files.databinding.FileMoveProgressBinding
import me.zhanghai.android.files.filejob.FileJobProgress
import me.zhanghai.android.files.filejob.FileJobProgressSnapshot

/** A passive progress strip confined to the file pane, below drawers and other screens. */
class FileMoveProgressView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {
    private val binding = FileMoveProgressBinding.inflate(LayoutInflater.from(context), this)
    private var scrollingView: View? = null
    private var floatingActions: View? = null
    private var initialFloatingActionsBottomMargin = 0

    init {
        orientation = VERTICAL
        val horizontalPadding = (16 * resources.displayMetrics.density).toInt()
        val verticalPadding = (8 * resources.displayMetrics.density).toInt()
        setPadding(horizontalPadding, verticalPadding, horizontalPadding, verticalPadding)
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateReservedSpace() }
    }

    internal fun bind(owner: LifecycleOwner, scrollingView: View, floatingActions: View) {
        this.scrollingView = scrollingView
        this.floatingActions = floatingActions
        initialFloatingActionsBottomMargin =
            (floatingActions.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
        FileJobProgress.liveData.observe(owner, ::showProgress)
    }

    private fun showProgress(jobs: List<FileJobProgressSnapshot>) {
        val job = jobs.firstOrNull()
        isVisible = job != null
        if (job != null) {
            binding.titleText.text = if (jobs.size == 1) job.title else context.getString(
                R.string.file_move_progress_multiple_format, jobs.size
            )
            binding.detailText.text = job.text ?: if (jobs.size > 1) job.title else null
            binding.detailText.isVisible = !binding.detailText.text.isNullOrEmpty()
            binding.transferProgress.isIndeterminate = job.indeterminate || job.max <= 0
            if (!binding.transferProgress.isIndeterminate) {
                binding.transferProgress.max = job.max
                binding.transferProgress.progress = job.progress.coerceIn(0, job.max)
            }
        }
        updateReservedSpace()
    }

    private fun updateReservedSpace() {
        val reservedHeight = if (isVisible) height else 0
        // The content container places the strip above the system navigation inset. Reserve
        // that margin as well so even rows drawn outside RecyclerView padding remain reachable.
        val scrollingMargin = if (isVisible) {
            reservedHeight + (layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
        } else 0
        scrollingView?.setBottomMargin(scrollingMargin)
        floatingActions?.setBottomMargin(initialFloatingActionsBottomMargin + reservedHeight)
    }

    private fun View.setBottomMargin(margin: Int) {
        val params = layoutParams as ViewGroup.MarginLayoutParams
        if (params.bottomMargin != margin) {
            params.bottomMargin = margin
            layoutParams = params
        }
    }
}
