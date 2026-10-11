/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import me.zhanghai.android.files.cryptomator.isRawVaultCiphertextPath

/** Checks for paths inside an encrypted vault without blocking the UI thread on remote providers. */
internal suspend fun hasRawVaultCiphertextPath(paths: Collection<Path>): Boolean =
    runInterruptible(Dispatchers.IO) {
        paths.any { it.isRawVaultCiphertextPath }
    }
