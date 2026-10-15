/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import java.io.IOException
import java.text.Normalizer
import java8.nio.file.Path

/** Chooses one stable comparison spelling when either endpoint uses Nextcloud's NFC names. */
internal class SyncPathNames private constructor(
    private val leftIsNextcloud: Boolean,
    private val rightIsNextcloud: Boolean
) {
    private val enabled = leftIsNextcloud || rightIsNextcloud
    private var displayByCanonicalPath: Map<String, String> = emptyMap()

    fun validateBaseline(baseline: Map<String, SyncEntry>) {
        if (enabled) validateCanonicalPaths(baseline, "baseline")
    }

    fun align(
        left: Map<String, SyncEntry>,
        right: Map<String, SyncEntry>,
        baseline: Map<String, SyncEntry>
    ): SyncPathSnapshots {
        if (!enabled) return SyncPathSnapshots(left, right, baseline)
        validateCanonicalPaths(left, "left snapshot")
        validateCanonicalPaths(right, "right snapshot")
        validateCanonicalPaths(baseline, "baseline")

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
        displayByCanonicalPath = displays

        return SyncPathSnapshots(
            mapSnapshot(left), mapSnapshot(right), mapSnapshot(baseline)
        )
    }

    fun mapSnapshot(snapshot: Map<String, SyncEntry>): Map<String, SyncEntry> {
        if (!enabled) return snapshot
        validateCanonicalPaths(snapshot, "snapshot")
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

    private data class Candidate(val path: String, val priority: Int)

    companion object {
        fun forRoots(left: Path, right: Path): SyncPathNames =
            SyncPathNames(isNextcloudPath(left), isNextcloudPath(right))

        /** Convert a logical path to the spelling used when addressed through a Nextcloud root. */
        fun normalizeRelativePath(path: String): String = path.split('/')
            .joinToString("/") { Normalizer.normalize(it, Normalizer.Form.NFC) }

        fun validateCanonicalPaths(snapshot: Map<String, SyncEntry>, label: String) {
            val seen = HashSet<String>(snapshot.size)
            for (path in snapshot.keys) {
                if (!seen.add(canonicalPath(path))) {
                    throw IOException("Ambiguous Unicode-equivalent paths in $label")
                }
            }
        }

        private fun canonicalPath(path: String): String = normalizeRelativePath(path)
    }
}

internal data class SyncPathSnapshots(
    val left: Map<String, SyncEntry>,
    val right: Map<String, SyncEntry>,
    val baseline: Map<String, SyncEntry>
)

