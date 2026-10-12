/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.content.Context
import android.content.Intent
import java8.nio.file.Path
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.file.guessFromPath
import me.zhanghai.android.files.file.isAudio
import me.zhanghai.android.files.file.isImage
import me.zhanghai.android.files.file.isVideo
import me.zhanghai.android.files.filelist.FileListActivity
import me.zhanghai.android.files.util.createViewIntent
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.viewer.image.ImageViewerActivity
import me.zhanghai.android.files.viewer.video.VideoPreviewActivity

internal object SyncPreviewIntents {
    fun create(
        context: Context,
        path: Path,
        directory: Boolean,
        mimeTypeOverride: MimeType? = null
    ): Intent {
        if (directory) return FileListActivity.createViewIntent(path)
        val mimeType = mimeTypeOverride ?: MimeType.guessFromPath(path.toString())
        return when {
            mimeType.isImage -> Intent(context, ImageViewerActivity::class.java)
                .setAction(Intent.ACTION_VIEW).setType(mimeType.value).apply {
                    extraPath = path
                    ImageViewerActivity.putExtras(this, listOf(path), 0, listOf(mimeType.value))
                    putExtra(ImageViewerActivity.EXTRA_READ_ONLY_PREVIEW, true)
                }
            mimeType.isAudio || mimeType.isVideo -> VideoPreviewActivity.createIntent(context, path, mimeType)
            else -> path.fileProviderUri.createViewIntent(mimeType).apply { extraPath = path }
        }
    }
}
