/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.video

import android.content.Context
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.time.Duration
import me.zhanghai.android.files.R
import me.zhanghai.android.files.databinding.FilePropertiesTabItemBinding
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.asFileSize
import me.zhanghai.android.files.file.format
import me.zhanghai.android.files.util.layoutInflater

/** An ephemeral snapshot: vault metadata never enters fragment arguments or saved state. */
internal fun createVideoDetailsDialog(
    context: Context,
    name: String,
    mimeType: MimeType,
    size: Long?,
    playbackInfo: VideoPlaybackInfo?,
    secure: Boolean
): AlertDialog {
    val unknown = context.getString(R.string.unknown)
    val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        val padding = (24 * resources.displayMetrics.density + 0.5f).toInt()
        setPadding(padding, 0, padding, 0)
        isSaveEnabled = false
        isSaveFromParentEnabled = false
    }
    fun addDetail(label: Int, value: String) {
        val binding = FilePropertiesTabItemBinding.inflate(context.layoutInflater, content, false)
        binding.textInputLayout.hint = context.getString(label)
        binding.text.setText(value)
        binding.text.isSaveEnabled = false
        binding.root.isSaveEnabled = false
        content.addView(binding.root)
    }
    addDetail(R.string.file_properties_basic_name, name)
    addDetail(R.string.file_properties_basic_type, mimeType.value)
    val effectiveSize = size ?: playbackInfo?.sizeBytes
    addDetail(R.string.file_properties_basic_size,
        effectiveSize?.asFileSize()?.formatHumanReadable(context) ?: unknown)
    addDetail(
        R.string.file_properties_media_duration,
        playbackInfo?.durationMs?.takeIf { it > 0 }?.let { Duration.ofMillis(it).format() } ?: unknown
    )
    val width = playbackInfo?.width
    val height = playbackInfo?.height
    addDetail(
        R.string.file_properties_media_dimensions,
        if (width != null && width > 0 && height != null && height > 0) {
            context.getString(R.string.file_properties_media_dimensions_format, width, height)
        } else {
            unknown
        }
    )
    val scrollView = ScrollView(context).apply {
        isSaveEnabled = false
        isSaveFromParentEnabled = false
        addView(content, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
    }
    return MaterialAlertDialogBuilder(context)
        .setTitle(R.string.video_details_title)
        .setView(scrollView)
        .setPositiveButton(android.R.string.ok, null)
        .create()
        .also { dialog ->
            if (secure) dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
}
