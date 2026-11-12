/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.doOnLayout
import com.google.android.material.button.MaterialButton
import java.nio.charset.Charset
import me.zhanghai.android.files.R

/** Shows archive-specific status and a direct route to its display settings. */
class ArchiveStatusView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {
    private val downloadStatus: TextView
    private val encodingStatus: TextView
    private val changeButton: MaterialButton
    private var downloadLineHeight = 0
    private var bindingRevision = 0L

    init {
        LayoutInflater.from(context).inflate(R.layout.archive_status_view, this, true)
        downloadStatus = findViewById(R.id.archiveDownloadStatus)
        encodingStatus = findViewById(R.id.archiveEncodingStatus)
        changeButton = findViewById(R.id.archiveEncodingChange)
        visibility = View.GONE
    }

    fun bind(downloading: Boolean, charsetName: String?, completed: Boolean = false, onChange: () -> Unit) {
        val revision = ++bindingRevision
        if (!downloading && !completed && charsetName.isNullOrEmpty()) {
            downloadLineHeight = 0
            downloadStatus.minimumHeight = 0
            downloadStatus.visibility = View.GONE
            encodingStatus.visibility = View.GONE
            changeButton.visibility = View.GONE
            changeButton.setOnClickListener(null)
            visibility = View.GONE
            return
        }
        downloadStatus.visibility = if (downloading || completed) View.VISIBLE else View.GONE
        if (downloading) {
            downloadStatus.minimumHeight = 0
            downloadStatus.setText(R.string.archive_encoding_download_status)
            downloadStatus.doOnLayout {
                if (bindingRevision == revision) downloadLineHeight = it.height
            }
        } else if (completed) {
            // Completion must not collapse the header and move the page being read.
            downloadStatus.minimumHeight = downloadLineHeight
            downloadStatus.setText(R.string.archive_encoding_download_complete_status)
        } else {
            downloadLineHeight = 0
            downloadStatus.minimumHeight = 0
        }
        encodingStatus.visibility = if (charsetName.isNullOrEmpty()) View.GONE else View.VISIBLE
        if (!charsetName.isNullOrEmpty()) {
            encodingStatus.text = if (isShiftJis(charsetName)) {
                context.getString(R.string.archive_encoding_japanese_status)
            } else {
                context.getString(R.string.archive_encoding_charset_status, charsetName)
            }
        }
        changeButton.visibility = View.VISIBLE
        changeButton.setOnClickListener { onChange() }
        visibility = View.VISIBLE
    }

    private fun isShiftJis(charsetName: String): Boolean = try {
        Charset.forName(charsetName).name().equals("windows-31j", ignoreCase = true)
    } catch (_: IllegalArgumentException) {
        charsetName.equals("windows-31j", ignoreCase = true)
    }
}
