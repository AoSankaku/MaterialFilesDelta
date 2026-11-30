/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.storage

import java8.nio.file.Path
import me.zhanghai.android.files.provider.webdav.WebDavPath
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.valueCompat

internal fun isNextcloudPath(path: Path, storages: List<Storage> = Settings.STORAGES.valueCompat): Boolean {
    val webDavPath = path as? WebDavPath ?: return false
    val normalizedPath = webDavPath.normalize()
    return storages.any { storage ->
        when (storage) {
            is NextcloudServer -> storage.authority == webDavPath.authority &&
                normalizedPath.startsWith(storage.path.normalize())
            // A saved bookmark may be above the account route; inspect the selected path.
            is WebDavServer -> storage.authority == webDavPath.authority &&
                normalizedPath.startsWith(storage.path.normalize()) && hasNextcloudDavRoot(normalizedPath)
            else -> false
        }
    }
}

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
