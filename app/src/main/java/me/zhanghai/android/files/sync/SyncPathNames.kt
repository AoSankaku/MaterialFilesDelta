/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import java.text.Normalizer
import java8.nio.file.Path
import me.zhanghai.android.files.storage.isNextcloudPath

/** Chooses one stable comparison spelling when either endpoint uses Nextcloud's NFC names. */
internal class SyncPathNames private constructor(
    private val leftIsNextcloud: Boolean,
    private val rightIsNextcloud: Boolean
) {
    private val enabled = leftIsNextcloud || rightIsNextcloud
    private var displayByCanonicalPath: Map<String, String> = emptyMap()

    fun validateBaseline(baseline: Map<String, SyncEntry>) {
        SyncPlanner.validateSnapshot(baseline, allowHistoryUncertain = true)
    }

    fun align(
        left: Map<String, SyncEntry>,
        right: Map<String, SyncEntry>,
        baseline: Map<String, SyncEntry>
    ): SyncPathSnapshots {
        if (!enabled) return SyncPathSnapshots(left, right, baseline)

        // A current tree must have a single physical spelling for every NFC name and directory
        // prefix. Its history, however, may contain aliases left by earlier versions of the app.
        validateCanonicalPaths(left, "left snapshot", SyncSide.LEFT)
        validateCanonicalPaths(right, "right snapshot", SyncSide.RIGHT)
        SyncPlanner.validateSnapshot(baseline, allowHistoryUncertain = true)

        val candidates = LinkedHashMap<String, MutableList<Candidate>>()
        fun collect(snapshot: Map<String, SyncEntry>, priority: Int) {
            for (path in snapshot.keys) {
                val segments = path.split('/')
                val prefix = StringBuilder()
                for (segment in segments) {
                    if (prefix.isNotEmpty()) prefix.append('/')
                    prefix.append(segment)
                    val spelling = prefix.toString()
                    candidates.getOrPut(canonicalPath(spelling), ::mutableListOf)
                        .add(Candidate(spelling, priority))
                }
            }
        }

        collect(left, sidePriority(leftIsNextcloud))
        collect(right, sidePriority(rightIsNextcloud))
        collect(baseline, 1)

        val displays = chooseDisplays(candidates)
        displayByCanonicalPath = displays

        // Legacy baselines can contain multiple raw paths that Nextcloud now resolves to one
        // NFC path. Preserve identical file history, but make ambiguous content or directory
        // history explicitly unknown so neither side's spelling is guessed to be authoritative.
        val groups = baseline.entries.groupBy { canonicalPath(it.key) }
        val unknownRoots = mutableSetOf<String>()
        val rawDirectorySpellings = mutableMapOf<String, MutableSet<String>>()
        for ((path, entry) in baseline) {
            val segments = path.split('/')
            var prefix = ""
            for (index in segments.indices) {
                prefix = if (prefix.isEmpty()) segments[index] else "$prefix/${segments[index]}"
                if (index < segments.lastIndex || entry.directory) {
                    rawDirectorySpellings.getOrPut(canonicalPath(prefix), ::mutableSetOf).add(prefix)
                }
            }
            if (entry.isUnknownHistory) unknownRoots += canonicalPath(path)
        }
        rawDirectorySpellings.forEach { (canonical, spellings) ->
            if (spellings.size > 1) unknownRoots += canonical
        }

        for ((canonical, aliases) in groups) {
            if (aliases.size <= 1) continue
            val values = aliases.map { it.value }
            val canMergeIdenticalFiles = values.all { !it.directory && !it.isUnknownHistory } &&
                values.distinct().size == 1
            if (!canMergeIdenticalFiles) unknownRoots += canonical
        }

        for (path in groups.keys) {
            var ancestor = parentPath(path)
            while (ancestor != null) {
                if (groups[ancestor].orEmpty().any { !it.value.directory }) {
                    unknownRoots += ancestor
                }
                ancestor = parentPath(ancestor)
            }
        }

        val alignedLeft = mapSnapshot(left, SyncSide.LEFT)
        val alignedRight = mapSnapshot(right, SyncSide.RIGHT)
        val alignedBaseline = linkedMapOf<String, SyncEntry>()
        for ((canonical, aliases) in groups.toSortedMap()) {
            val displayPath = displays[canonical] ?: canonical
            val value = if (isUnknownUnder(unknownRoots, canonical)) {
                SyncEntry.UNKNOWN_HISTORY
            } else {
                aliases.first().value
            }
            alignedBaseline[displayPath] = value
        }

        // Keep uncertainty for historical descendants even if they are absent from the current
        // trees, and extend it to newly observed descendants before a per-path checkpoint.
        val allCurrentPaths = alignedLeft.keys + alignedRight.keys
        for (root in unknownRoots) {
            val displayRoot = displays[root] ?: root
            alignedBaseline.putIfAbsent(displayRoot, SyncEntry.UNKNOWN_HISTORY)
        }
        for (path in (allCurrentPaths + alignedBaseline.keys).toSet()) {
            if (isUnknownUnder(unknownRoots, canonicalPath(path))) {
                alignedBaseline[path] = SyncEntry.UNKNOWN_HISTORY
            }
        }

        return SyncPathSnapshots(alignedLeft, alignedRight, alignedBaseline.toSortedMap())
    }

    fun mapSnapshot(snapshot: Map<String, SyncEntry>, side: SyncSide? = null): Map<String, SyncEntry> {
        if (!enabled) return snapshot
        validateCanonicalPaths(snapshot, "snapshot", side)
        return snapshot.entries.associate { (path, entry) ->
            (displayByCanonicalPath[canonicalPath(path)] ?: canonicalPath(path)) to entry
        }.toSortedMap()
    }

    fun physicalRelativePath(side: SyncSide, relativePath: String): String =
        if (isNextcloud(side)) normalizeRelativePath(relativePath) else relativePath

    private fun isNextcloud(side: SyncSide): Boolean = when (side) {
        SyncSide.LEFT -> leftIsNextcloud
        SyncSide.RIGHT -> rightIsNextcloud
    }

    private fun sidePriority(isNextcloud: Boolean): Int = if (!isNextcloud) 0 else 2

    private fun chooseDisplays(candidates: Map<String, List<Candidate>>): Map<String, String> {
        val displays = LinkedHashMap<String, String>()
        for (canonical in candidates.keys.sortedWith(compareBy({ it.count { char -> char == '/' } }, { it }))) {
            val parent = canonical.substringBeforeLast('/', "").ifEmpty { null }
            val parentDisplay = parent?.let { displays[it] ?: it }
            val chosen = candidates.getValue(canonical)
                .minWithOrNull(compareBy<Candidate>({ it.priority }, { it.path }))!!
            val chosenSegment = if (chosen.priority >= 2) canonical.substringAfterLast('/')
                else chosen.path.substringAfterLast('/')
            displays[canonical] = if (parentDisplay == null) chosenSegment
                else "$parentDisplay/$chosenSegment"
        }
        return displays
    }

    private fun isUnknownUnder(roots: Set<String>, canonicalPath: String): Boolean =
        generateSequence(canonicalPath) { parentPath(it) }.any(roots::contains)

    private fun parentPath(path: String): String? = path.substringBeforeLast('/', "").ifEmpty { null }

    private data class Candidate(val path: String, val priority: Int)

    companion object {
        fun forRoots(left: Path, right: Path): SyncPathNames =
            SyncPathNames(isNextcloudPath(left), isNextcloudPath(right))

        /** Convert a logical path to the spelling used when addressed through a Nextcloud root. */
        fun normalizeRelativePath(path: String): String = path.split('/')
            .joinToString("/") { Normalizer.normalize(it, Normalizer.Form.NFC) }

        fun validateCanonicalPaths(
            snapshot: Map<String, SyncEntry>,
            label: String,
            side: SyncSide? = null
        ) {
            SyncPlanner.validateSnapshot(snapshot)
            val seen = HashMap<String, String>(snapshot.size)
            val directorySpellings = mutableMapOf<String, String>()
            for ((path, entry) in snapshot) {
                val segments = path.split('/')
                var prefix = ""
                for (index in segments.indices) {
                    prefix = if (prefix.isEmpty()) segments[index] else "$prefix/${segments[index]}"
                    if (index < segments.lastIndex || entry.directory) {
                        val canonicalPrefix = canonicalPath(prefix)
                        val previous = directorySpellings.putIfAbsent(canonicalPrefix, prefix)
                        if (previous != null && previous != prefix) {
                            throw AmbiguousSyncPathException(minOf(previous, prefix), side)
                        }
                    }
                }
                val canonical = canonicalPath(path)
                val previous = seen.putIfAbsent(canonical, path)
                if (previous != null && previous != path) {
                    throw AmbiguousSyncPathException(minOf(previous, path), side)
                }
            }
            val canonicalFiles = snapshot.filterValues { !it.directory }.keys.associateBy(::canonicalPath)
            for (path in snapshot.keys) {
                var ancestor = parentPath(canonicalPath(path))
                while (ancestor != null) {
                    canonicalFiles[ancestor]?.let { filePath ->
                        throw AmbiguousSyncPathException(filePath, side)
                    }
                    ancestor = parentPath(ancestor)
                }
            }
        }

        private fun parentPath(path: String): String? = path.substringBeforeLast('/', "").ifEmpty { null }
        private fun canonicalPath(path: String): String = normalizeRelativePath(path)
    }
}

internal data class SyncPathSnapshots(
    val left: Map<String, SyncEntry>,
    val right: Map<String, SyncEntry>,
    val baseline: Map<String, SyncEntry>
)
