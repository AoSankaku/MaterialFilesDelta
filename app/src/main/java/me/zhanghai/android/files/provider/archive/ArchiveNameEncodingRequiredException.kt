/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.archive

import android.content.Context
import java.util.Collections
import java.util.IdentityHashMap
import java8.nio.file.Path
import me.zhanghai.android.files.fileaction.ArchiveNameEncodingDialogActivity
import me.zhanghai.android.files.fileaction.ArchiveNameEncodingDialogFragment
import me.zhanghai.android.files.provider.archive.archiver.ArchiveNameEncodingSuggestion
import me.zhanghai.android.files.provider.common.UserAction
import me.zhanghai.android.files.provider.common.UserActionRequiredException
import me.zhanghai.android.files.util.createIntent
import me.zhanghai.android.files.util.putArgs
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume

class ArchiveNameEncodingRequiredException(
    val path: Path,
    val suggestion: ArchiveNameEncodingSuggestion,
    val revision: Long = path.archiveNameEncodingState.revision
) : UserActionRequiredException(path.toString(), null, "ZIP filename encoding needs confirmation") {
    override fun getUserAction(continuation: Continuation<Boolean>, context: Context): UserAction =
        UserAction(
            ArchiveNameEncodingDialogActivity::class.createIntent().putArgs(
                ArchiveNameEncodingDialogFragment.Args(
                    path, suggestion.charsetName, suggestion.originalName, suggestion.repairedName,
                    listener = { continuation.resume(it) },
                    expectedRevision = revision
                )
            ), ArchiveNameEncodingDialogFragment.getTitle(context),
            ArchiveNameEncodingDialogFragment.getMessage(path, suggestion, context)
        )

    companion object {
        fun find(error: Throwable?): ArchiveNameEncodingRequiredException? {
            val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
            var current = error
            repeat(16) {
                val cause = current ?: return null
                if (!visited.add(cause)) return null
                if (cause is ArchiveNameEncodingRequiredException) return cause
                current = cause.cause
            }
            return null
        }
    }
}
