/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import java.io.DataOutputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.TreeSet
import me.zhanghai.android.files.util.toHexString

/** Stores per-root selection drafts only while the conflict scope remains byte-for-byte stable. */
internal object SyncResolutionMemory {
    fun capture(
        mode: SyncMode,
        comparison: SyncComparison,
        resolution: SyncResolution
    ): Map<String, SyncRememberedChoice> {
        if (resolution.mirrorSide != null ||
            resolution.comparisonFingerprint != comparison.originalPlanFingerprint
        ) return emptyMap()

        val roots = comparison.conflictRoots
        if (resolution.choices.keys != roots.toSet()) return emptyMap()
        val paths = allPaths(comparison)

        return roots.associateWith { root ->
            SyncRememberedChoice(resolution.choices.getValue(root), scopeFingerprint(mode, comparison, root, paths))
        }
    }

    fun restore(
        mode: SyncMode,
        comparison: SyncComparison,
        rememberedChoices: Map<String, SyncRememberedChoice>
    ): Map<String, SyncSide> {
        if (rememberedChoices.isEmpty()) return emptyMap()
        val roots = comparison.conflictRoots.toSet()
        val paths = allPaths(comparison)
        return buildMap {
            for ((root, remembered) in rememberedChoices) {
                if (root !in roots || !isValidFingerprint(remembered.scopeFingerprint)) continue
                val currentFingerprint = runCatching { scopeFingerprint(mode, comparison, root, paths) }
                    .getOrNull() ?: continue
                if (currentFingerprint == remembered.scopeFingerprint) put(root, remembered.side)
            }
        }
    }

    fun prune(
        mode: SyncMode,
        comparison: SyncComparison,
        rememberedChoices: Map<String, SyncRememberedChoice>
    ): Map<String, SyncRememberedChoice> {
        val matching = restore(mode, comparison, rememberedChoices).keys
        return rememberedChoices.filterKeys { it in matching }
    }

    private fun scopeFingerprint(
        mode: SyncMode,
        comparison: SyncComparison,
        root: String,
        allPaths: TreeSet<String>
    ): String {
        SyncPlanner.validateRelativePath(root)
        require(root in comparison.conflictRoots) { "The remembered choice is not a conflict root" }

        val scopePaths = TreeSet<String>()
        if (root in allPaths) scopePaths += root
        val descendantPrefix = "$root/"
        for (path in allPaths.tailSet(descendantPrefix, true)) {
            if (!path.startsWith(descendantPrefix)) break
            scopePaths += path
        }
        var ancestor = root.substringBeforeLast('/', "")
        while (ancestor.isNotEmpty()) {
            if (ancestor in allPaths) scopePaths += ancestor
            ancestor = ancestor.substringBeforeLast('/', "")
        }
        val digest = MessageDigest.getInstance("SHA-256")
        DataOutputStream(DigestOutputStream(DISCARDING_OUTPUT_STREAM, digest)).use { output ->
            fun string(value: String) {
                val bytes = value.toByteArray(Charsets.UTF_8)
                output.writeInt(bytes.size)
                output.write(bytes)
            }
            fun entry(value: SyncEntry?) {
                if (value == null) {
                    output.writeBoolean(false)
                } else {
                    output.writeBoolean(true)
                    output.writeBoolean(value.directory)
                    output.writeLong(value.size)
                    string(value.digest)
                    output.writeBoolean(value.isUnknownHistory)
                }
            }

            string("material-files-sync-resolution-memory-v1")
            string(comparison.identity)
            string(mode.name)
            string(root)
            output.writeInt(scopePaths.size)
            for (path in scopePaths) {
                string(path)
                entry(comparison.left[path])
                entry(comparison.right[path])
                entry(comparison.baseline[path])
            }
        }
        return digest.digest().toHexString().lowercase(Locale.ROOT)
    }

    private fun allPaths(comparison: SyncComparison): TreeSet<String> = TreeSet<String>().apply {
        addAll(comparison.left.keys)
        addAll(comparison.right.keys)
        addAll(comparison.baseline.keys)
    }

    private fun isValidFingerprint(value: String): Boolean = FINGERPRINT_PATTERN.matches(value)

    private val FINGERPRINT_PATTERN = Regex("[0-9a-f]{64}")
    private val DISCARDING_OUTPUT_STREAM = object : OutputStream() {
        override fun write(value: Int) = Unit
        override fun write(bytes: ByteArray, offset: Int, length: Int) = Unit
    }
}
