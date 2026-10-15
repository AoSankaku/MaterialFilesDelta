/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import java8.nio.file.Path
import me.zhanghai.android.files.provider.webdav.WebDavPath
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.NextcloudServer
import me.zhanghai.android.files.storage.Storage
import me.zhanghai.android.files.storage.WebDavServer
import me.zhanghai.android.files.util.valueCompat

internal fun isNextcloudUploadHashEligible(stage: Path): Boolean =
    isNextcloudPath(stage)

internal fun isNextcloudPath(path: Path): Boolean = isNextcloudPath(path, Settings.STORAGES.valueCompat)

internal fun isNextcloudPath(path: Path, storages: List<Storage>): Boolean {
    val webDavPath = path as? WebDavPath ?: return false
    val normalizedPath = webDavPath.normalize()
    return storages.any { storage ->
        when (storage) {
            is NextcloudServer -> storage.authority == webDavPath.authority &&
                isWithin(normalizedPath, storage.path)
            is WebDavServer -> storage.authority == webDavPath.authority &&
                isWithin(normalizedPath, storage.path) && hasNextcloudDavRoot(storage.path.normalize())
            else -> false
        }
    }
}

internal fun isNextcloudUploadHashEligible(stage: Path, storages: List<Storage>): Boolean {
    return isNextcloudPath(stage, storages)
}

private fun isWithin(stage: Path, savedRoot: Path): Boolean = stage.startsWith(savedRoot.normalize())

private fun hasNextcloudDavRoot(path: Path): Boolean {
    val segments = (0 until path.nameCount).map { path.getName(it).toString() }
    for (index in segments.indices) {
        if (segments[index] != "remote.php") continue
        if (segments.getOrNull(index + 1) == "webdav") return true
        if (segments.getOrNull(index + 1) == "dav" &&
            segments.getOrNull(index + 2) == "files" &&
            segments.getOrNull(index + 3)?.let {
                it.isNotEmpty() && it != "." && it != ".." && it.none(Char::isISOControl)
            } == true
        ) {
            return true
        }
    }
    return false
}
