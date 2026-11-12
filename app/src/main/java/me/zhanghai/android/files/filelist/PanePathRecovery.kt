/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import java.io.IOException
import java.util.concurrent.CancellationException
import java8.nio.file.Files
import java8.nio.file.Path
import java8.nio.file.NoSuchFileException
import java8.nio.file.NotDirectoryException
import me.zhanghai.android.files.provider.archive.isArchivePath

/** A temporary permission or connection failure must not discard a saved pane location. */
internal fun isMissingPanePathFailure(throwable: Throwable): Boolean {
    val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
    var cause: Throwable? = throwable
    while (cause != null && visited.add(cause)) {
        if (cause is NoSuchFileException || cause is NotDirectoryException) return true
        cause = cause.cause
    }
    return false
}

/** Find a usable ancestor for an ordinary folder; archive failures keep their error page. */
internal fun recoverPanePath(
    invalidPath: Path,
    internalStoragePath: Path,
    isCancelled: () -> Boolean = { false }
): Path? {
    if (invalidPath.isArchivePath) {
        if (isCancelled()) throw CancellationException("Pane recovery was cancelled")
        return null
    }
    return findAccessibleParent(
        start = invalidPath,
        fallback = internalStoragePath,
        parent = { it.parent },
        isAccessibleDirectory = ::isAccessibleDirectory,
        isCancelled = isCancelled
    )
}

/** Pure ancestor walk used to keep inaccessible providers and cancellation behavior testable. */
internal fun <T : Any> findAccessibleParent(
    start: T,
    fallback: T,
    parent: (T) -> T?,
    isAccessibleDirectory: (T) -> Boolean,
    isCancelled: () -> Boolean = { false }
): T {
    if (isCancelled()) throw CancellationException("Pane recovery was cancelled")
    val visited = HashSet<T>()
    var candidate = parent(start)
    while (candidate != null && visited.add(candidate)) {
        if (isCancelled()) throw CancellationException("Pane recovery was cancelled")
        val accessible = try {
            isAccessibleDirectory(candidate)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (accessible) return candidate
        candidate = parent(candidate)
    }
    if (isCancelled()) throw CancellationException("Pane recovery was cancelled")
    return fallback
}

private fun isAccessibleDirectory(path: Path): Boolean = try {
    if (!Files.isDirectory(path)) {
        false
    } else {
        Files.newDirectoryStream(path).use {
            // Some providers defer permission and existence checks until iteration starts.
            it.iterator().hasNext()
            true
        }
    }
} catch (_: IOException) {
    false
} catch (_: SecurityException) {
    false
} catch (_: UnsupportedOperationException) {
    false
}
