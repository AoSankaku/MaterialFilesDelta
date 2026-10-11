/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filejob

import java.io.IOException
import java.io.InterruptedIOException

internal class BatchRenameRecoveryException(val locations: List<String>, cause: Exception) :
    IOException("Rename recovery failed. Files remain at: ${locations.joinToString()}", cause)

/** Stages siblings first so swaps and cycles work without replacing any existing file. */
internal fun <T> performBatchRename(
    renames: List<Pair<T, T>>,
    exists: (T) -> Boolean,
    temporaryPath: (T) -> T,
    move: (T, T) -> T,
    checkCanceled: () -> Unit = {},
    sameFile: (T, T) -> Boolean = { _, _ -> false }
) {
    require(renames.map { it.first }.distinct().size == renames.size) { "Duplicate rename source" }
    require(renames.map { it.second }.distinct().size == renames.size) { "Duplicate rename target" }
    val changes = renames.filter { it.first != it.second }
    val sources = changes.mapTo(mutableSetOf()) { it.first }
    for ((source, target) in changes) {
        if (!exists(source)) throw IOException("Rename source is missing: $source")
        if (target !in sources && exists(target) && sources.none { sameFile(it, target) }) {
            throw IOException("Rename target already exists: $target")
        }
    }
    val reserved = renames.flatMapTo(mutableSetOf()) { listOf(it.first, it.second) }
    val entries = changes.map { (source, target) ->
        val temporary = temporaryPath(source)
        if (!reserved.add(temporary) || exists(temporary)) {
            throw IOException("Rename temporary path already exists: $temporary")
        }
        RenameEntry(source, target, temporary, source)
    }
    fun reconcileEntry(entry: RenameEntry<T>, exception: Exception) {
        if (entry.location != null) return
        val source = entry.possibleLocations[0]
        val target = entry.possibleLocations[1]
        try {
            val sourceExists = exists(source)
            val targetExists = exists(target)
            if (sourceExists && !targetExists) entry.location = source
            if (!sourceExists && targetExists) entry.location = target
        } catch (lookupException: Exception) {
            exception.addSuppressed(lookupException)
        }
    }
    fun moveEntry(entry: RenameEntry<T>, target: T) {
        if (exists(target)) throw IOException("Rename target already exists: $target")
        val source = checkNotNull(entry.location)
        var completed = false
        try {
            entry.location = move(source, target)
            completed = true
            if (entry.location != target) {
                throw IOException("The storage provider changed the requested name: ${entry.location}")
            }
        } catch (exception: Exception) {
            if (completed) throw exception
            // Some document providers can complete a rename and then throw while updating metadata.
            entry.location = null
            entry.possibleLocations = listOf(source, target)
            reconcileEntry(entry, exception)
            throw exception
        }
    }
    try {
        for (entry in entries) {
            checkCanceled()
            moveEntry(entry, entry.temporary)
        }
        for (entry in entries) {
            checkCanceled()
            entry.publishAttempted = true
            moveEntry(entry, entry.target)
        }
    } catch (exception: Exception) {
        // Cancellation must not prevent recovery of files already moved to temporary names.
        val wasInterrupted = Thread.interrupted()
        try {
            // A successful move may throw on cancellation; retry lookup with the flag cleared.
            for (entry in entries) reconcileEntry(entry, exception)
            for (entry in entries.asReversed()) {
                if (entry.publishAttempted && entry.location != null && entry.location != entry.source &&
                    entry.location != entry.temporary) {
                    try {
                        moveEntry(entry, entry.temporary)
                    } catch (recoveryException: Exception) {
                        exception.addSuppressed(recoveryException)
                    }
                }
            }
            for (entry in entries.asReversed()) {
                if (entry.location != null && entry.location != entry.source) {
                    try {
                        moveEntry(entry, entry.source)
                    } catch (recoveryException: Exception) {
                        exception.addSuppressed(recoveryException)
                    }
                }
            }
            // A provider may have become unavailable during recovery. Do not offer Retry on a guess.
            for (entry in entries) {
                if (entry.location == entry.source) {
                    try {
                        if (!exists(entry.source)) {
                            entry.location = null
                            entry.possibleLocations = listOf(entry.source, entry.temporary, entry.target)
                        }
                    } catch (lookupException: Exception) {
                        exception.addSuppressed(lookupException)
                        entry.location = null
                        entry.possibleLocations = listOf(entry.source, entry.temporary, entry.target)
                    }
                }
            }
            val remaining = entries.filter { it.location != it.source }.flatMap { entry ->
                entry.location?.let { listOf(it.toString()) } ?: entry.possibleLocations.map { it.toString() }
            }.distinct()
            if (remaining.isNotEmpty()) throw BatchRenameRecoveryException(remaining, exception)
            throw exception
        } finally {
            if (wasInterrupted || exception is InterruptedIOException) Thread.currentThread().interrupt()
        }
    }
}

private data class RenameEntry<T>(
    val source: T,
    val target: T,
    val temporary: T,
    var location: T?,
    var possibleLocations: List<T> = emptyList(),
    var publishAttempted: Boolean = false
)

internal fun <T> batchRenameTargetsToNotify(movedTargets: Iterable<Pair<T, Boolean>>): List<T> =
    movedTargets.asSequence().filterNot { it.second }.map { it.first }.distinct().toList()
