/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import java.io.IOException

/** Two existing names on one side address the same Nextcloud-normalized name. */
internal class AmbiguousSyncPathException(
    val relativePath: String,
    val side: SyncSide? = null
) : IOException("Ambiguous Unicode-equivalent sync paths")
