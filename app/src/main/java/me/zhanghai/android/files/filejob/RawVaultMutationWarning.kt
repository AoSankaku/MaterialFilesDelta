/*
 * Copyright (c) 2026 Cryptomator vault integration contributors.
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filejob

import java8.nio.file.Path
import me.zhanghai.android.files.cryptomator.isRawVaultCiphertextPath

/** Runs [mutation] only after the caller has confirmed any raw vault destination or source. */
internal inline fun runWithRawVaultMutationWarning(
    paths: Iterable<Path>,
    confirm: () -> Boolean,
    mutation: () -> Unit
): Boolean {
    if (paths.any { it.isRawVaultCiphertextPath } && !confirm()) return false
    mutation()
    return true
}
