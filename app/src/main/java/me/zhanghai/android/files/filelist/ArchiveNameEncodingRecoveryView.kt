/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import com.google.android.material.button.MaterialButton
import me.zhanghai.android.files.R

/** A recoverable prompt shown when the user cancels ZIP-name confirmation. */
class ArchiveNameEncodingRecoveryView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : NestedScrollView(context, attrs, defStyleAttr) {
    private val titleView: TextView
    private val retryButton: MaterialButton
    private val keepButton: MaterialButton
    private var onRetry: (() -> Unit)? = null
    private var onKeep: (() -> Unit)? = null

    init {
        LayoutInflater.from(context).inflate(R.layout.archive_name_encoding_recovery_view, this, true)
        titleView = findViewById(R.id.archiveEncodingRecoveryTitle)
        retryButton = findViewById(R.id.archiveEncodingRetry)
        keepButton = findViewById(R.id.archiveEncodingKeep)
        retryButton.setOnClickListener { onRetry?.let { callback -> clear(); callback() } }
        keepButton.setOnClickListener { onKeep?.let { callback -> clear(); callback() } }
        clear()
    }

    fun show(onRetry: () -> Unit, onKeep: () -> Unit) {
        this.onRetry = onRetry
        this.onKeep = onKeep
        titleView.setText(R.string.archive_name_encoding_cancelled_title)
        findViewById<TextView>(R.id.archiveEncodingRecoveryMessage)
            .setText(R.string.archive_encoding_recovery_message)
        visibility = View.VISIBLE
        bringToFront()
    }

    fun clear() {
        onRetry = null
        onKeep = null
        titleView.text = ""
        findViewById<TextView>(R.id.archiveEncodingRecoveryMessage).text = ""
        scrollTo(0, 0)
        visibility = View.GONE
    }
}
