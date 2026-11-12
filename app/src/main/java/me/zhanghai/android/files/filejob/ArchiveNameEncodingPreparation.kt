/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filejob

import java.io.IOException
import me.zhanghai.android.files.provider.archive.ArchiveNameEncodingRequiredException

/** Resolve archive metadata decisions before the copy job can create destination files. */
internal fun <T : Any> prepareWithArchiveNameEncodingDecision(
    request: (ArchiveNameEncodingRequiredException) -> Boolean,
    prepare: () -> T
): T? {
    while (true) {
        try {
            return prepare()
        } catch (e: IOException) {
            val encodingRequest = ArchiveNameEncodingRequiredException.find(e) ?: throw e
            if (!request(encodingRequest)) return null
        }
    }
}
