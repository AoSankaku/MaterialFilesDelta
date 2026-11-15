/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.image

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import java8.nio.file.Path
import me.zhanghai.android.files.R
import me.zhanghai.android.files.cryptomator.isCryptomatorContentPath
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.fileProviderUri

/** Builds a read-only chooser for an already-resolved media path. */
internal fun createMediaOpenWithIntent(context: Context, path: Path, mimeType: MimeType): Intent? {
    if (path.isCryptomatorContentPath) return null

    val uri = path.fileProviderUri
    val viewIntent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mimeType.value)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        clipData = ClipData.newRawUri(path.fileName?.toString().orEmpty(), uri)
    }
    val chooserTitle = context.getString(R.string.media_open_with_title)
    val externalApps = context.packageManager.queryIntentActivities(
        viewIntent, PackageManager.MATCH_DEFAULT_ONLY
    ).filter { it.activityInfo.packageName != context.packageName }

    if (externalApps.isEmpty()) return null
    val chooser = if (Build.VERSION.SDK_INT >= 24) {
        Intent.createChooser(viewIntent, chooserTitle).apply {
            putExtra(
                Intent.EXTRA_EXCLUDE_COMPONENTS,
                arrayOf(ComponentName(context, ImageViewerActivity::class.java))
            )
        }
    } else {
        // API 23 has no exclude-components extra. Make the base target an external app and expose
        // the remaining external handlers as initial choices, so this viewer cannot reopen itself.
        val externalIntents = externalApps.map { resolveInfo ->
            Intent(viewIntent).setComponent(ComponentName(
                resolveInfo.activityInfo.packageName, resolveInfo.activityInfo.name
            ))
        }
        Intent.createChooser(externalIntents.first(), chooserTitle).apply {
            val initialIntents = externalIntents.drop(1)
            if (initialIntents.isNotEmpty()) {
                putExtra(Intent.EXTRA_INITIAL_INTENTS, initialIntents.toTypedArray())
            }
        }
    }
    return chooser.apply {
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        clipData = ClipData.newRawUri(path.fileName?.toString().orEmpty(), uri)
    }
}
