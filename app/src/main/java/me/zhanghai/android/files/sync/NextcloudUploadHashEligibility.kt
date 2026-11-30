/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import java8.nio.file.Path
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.Storage
import me.zhanghai.android.files.storage.isNextcloudPath
import me.zhanghai.android.files.util.valueCompat

internal fun isNextcloudUploadHashEligible(stage: Path): Boolean =
    isNextcloudUploadHashEligible(stage, Settings.STORAGES.valueCompat)

internal fun isNextcloudUploadHashEligible(stage: Path, storages: List<Storage>): Boolean {
    // Inspect the containing directory so the stage filename cannot be mistaken for the
    // account segment of an incomplete /remote.php/dav/files bookmark.
    return stage.parent?.let { isNextcloudPath(it, storages) } == true
}
