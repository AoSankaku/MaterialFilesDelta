/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import java.io.DataOutputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.Locale
import me.zhanghai.android.files.util.toHexString

/** Builds a deterministic, content-based plan. This class never accesses a filesystem. */
object SyncPlanner {
    fun plan(
        mode: SyncMode,
        left: Map<String, SyncEntry>,
        right: Map<String, SyncEntry>,
        baseline: Map<String, SyncEntry>,
        identity: String = ""
    ): SyncPlan {
        validateSnapshot(left)
        validateSnapshot(right)
        validateSnapshot(baseline, allowHistoryUncertain = true)

        val operations = mutableListOf<SyncOperation>()
        val conflicts = sortedSetOf<String>()
        val allPaths = (left.keys + right.keys + baseline.keys).toSortedSet()

        // A removed tracked directory cannot race with edits/additions below it. In two-way
        // mode that would otherwise produce a parent delete and child create in one plan.
        for ((directory, previous) in baseline) {
            if (!previous.directory || previous.isUnknownHistory) continue
            val leftDirectory = left[directory]
            val rightDirectory = right[directory]
            if ((leftDirectory == null || !leftDirectory.directory) ||
                (rightDirectory == null || !rightDirectory.directory)
            ) {
                val survivingSide = when {
                    leftDirectory?.directory == true && rightDirectory?.directory != true -> SyncSide.LEFT
                    rightDirectory?.directory == true && leftDirectory?.directory != true -> SyncSide.RIGHT
                    else -> null
                }
                if (survivingSide != null) {
                    val surviving = if (survivingSide == SyncSide.LEFT) left else right
                    val removedSide = if (survivingSide == SyncSide.LEFT) right else left
                    val hasChangedDescendant = surviving.any { (path, entry) ->
                        isDescendant(path, directory) && baseline[path] != entry
                    }
                    if (hasChangedDescendant && removedSide[directory] == null && mode == SyncMode.TWO_WAY) {
                        conflicts += directory
                        surviving.keys.filter { isDescendant(it, directory) && baseline[it] != surviving[it] }
                            .forEach(conflicts::add)
                    }
                }
            }
        }

        for (path in allPaths) {
            val leftEntry = left[path]
            val rightEntry = right[path]
            val previous = baseline[path]

            if (leftEntry != null && rightEntry != null && leftEntry.directory != rightEntry.directory) {
                conflicts += path
                continue
            }

            if (hasUnknownHistoryAncestor(baseline, path)) {
                if (leftEntry != rightEntry) conflicts += path
                continue
            }

            if (previous == null) {
                when (mode) {
                    SyncMode.ONE_WAY -> {
                        when {
                            leftEntry == null -> Unit // Destination-only extras are never managed.
                            rightEntry == null -> addCopy(operations, SyncSide.LEFT, path, leftEntry, null)
                            leftEntry == rightEntry -> Unit
                            leftEntry.directory -> Unit // Both directories; descendants decide.
                            else -> addCopy(operations, SyncSide.LEFT, path, leftEntry, rightEntry)
                        }
                    }
                    SyncMode.TWO_WAY -> when {
                        leftEntry == null && rightEntry == null -> Unit
                        leftEntry == null -> addCopy(operations, SyncSide.RIGHT, path, rightEntry!!, null)
                        rightEntry == null -> addCopy(operations, SyncSide.LEFT, path, leftEntry, null)
                        leftEntry == rightEntry -> Unit
                        leftEntry.directory -> Unit
                        else -> conflicts += path
                    }
                }
                continue
            }

            val leftChanged = leftEntry != previous
            val rightChanged = rightEntry != previous
            when {
                leftChanged && rightChanged -> {
                    if (leftEntry != rightEntry) conflicts += path
                }
                leftChanged -> {
                    if (leftEntry == null) {
                        if (rightEntry != null) addDelete(operations, SyncSide.RIGHT, path, rightEntry)
                    } else {
                        addCopy(operations, SyncSide.LEFT, path, leftEntry, rightEntry)
                    }
                }
                rightChanged -> {
                    if (mode == SyncMode.ONE_WAY) {
                        conflicts += path
                    } else if (rightEntry == null) {
                        if (leftEntry != null) addDelete(operations, SyncSide.LEFT, path, leftEntry)
                    } else {
                        addCopy(operations, SyncSide.RIGHT, path, rightEntry, leftEntry)
                    }
                }
            }
        }

        // Conflicting subtrees are paused as a unit. Do not present operations which would
        // otherwise create children under a directory that the other side removed.
        operations.removeAll { operation ->
            conflicts.any { conflict ->
                operation.relativePath == conflict || isDescendant(operation.relativePath, conflict)
            }
        }

        // Keep destination-only descendants. A tracked directory may only be removed when all
        // descendants that currently exist there are also planned for deletion.
        val deletes = operations.filter { it.kind == SyncOperationKind.DELETE }
        val deleteKeys = deletes.map { it.side to it.relativePath }.toSet()
        operations.removeAll { operation ->
            if (operation.kind != SyncOperationKind.DELETE || operation.expectedTarget?.directory != true) {
                false
            } else {
                val targetSnapshot = if (operation.side == SyncSide.LEFT) left else right
                targetSnapshot.keys.any { child ->
                    isDescendant(child, operation.relativePath) &&
                        (operation.side to child) !in deleteKeys
                }
            }
        }

        val ordered = operations.distinct().sortedWith(OPERATION_ORDER)
        val conflictList = conflicts.toList()
        val deletionApproval = requiresDeletionApproval(ordered, baseline, left, right)
        val fingerprint = fingerprint(mode, left, right, baseline, ordered, conflictList, identity)
        return SyncPlan(ordered, conflictList, deletionApproval, fingerprint)
    }

    /** Resolves every conflict root against the exact comparison that the user reviewed. */
    fun resolve(
        mode: SyncMode,
        left: Map<String, SyncEntry>,
        right: Map<String, SyncEntry>,
        baseline: Map<String, SyncEntry>,
        resolution: SyncResolution,
        identity: String = ""
    ): SyncPlan {
        val normalPlan = plan(mode, left, right, baseline, identity)
        require(resolution.comparisonFingerprint == normalPlan.fingerprint) {
            "Sync comparison is stale"
        }
        require(normalPlan.conflicts.isNotEmpty()) { "There are no conflicts to resolve" }

        val roots = conflictRoots(normalPlan.conflicts)
        val mirrorSide = resolution.mirrorSide
        val selectedSides: Map<String, SyncSide> = if (mirrorSide != null) {
            require(resolution.choices.isEmpty()) { "Mirror resolution cannot include per-root choices" }
            mapOf("" to mirrorSide)
        } else {
            resolution.choices.keys.forEach(::validateRelativePath)
            require(resolution.choices.keys == roots.toSet()) {
                "A choice is required for each conflict root"
            }
            resolution.choices
        }

        // Full mirroring replaces the whole pair's ordinary plan. Per-conflict choices retain
        // the already-safe operations outside selected conflict roots.
        val operations = if (resolution.mirrorSide == null) {
            normalPlan.operations.toMutableList()
        } else {
            mutableListOf()
        }
        val deleteKeys = mutableSetOf<Pair<SyncSide, String>>()
        for ((root, sourceSide) in selectedSides.toSortedMap()) {
            val source = if (sourceSide == SyncSide.LEFT) left else right
            val targetSide = opposite(sourceSide)
            val target = if (targetSide == SyncSide.LEFT) left else right
            fun inScope(path: String): Boolean = root.isEmpty() || path == root || isDescendant(path, root)
            val sourcePaths = source.keys.filter(::inScope).toSet()
            val targetPaths = target.keys.filter(::inScope).toSet()

            val pathsToDelete = (targetPaths - sourcePaths).toMutableSet()
            for (path in sourcePaths.intersect(targetPaths)) {
                if (source.getValue(path).directory != target.getValue(path).directory) {
                    pathsToDelete += path
                }
            }

            // Removing a directory to replace it with a file requires removing its entire
            // captured subtree first. Ordinary subtree deletes retain source-missing guards.
            for (path in pathsToDelete.toList()) {
                if (target[path]?.directory == true && source[path]?.directory == false) {
                    targetPaths.filterTo(pathsToDelete) { isDescendant(it, path) }
                }
            }

            for (path in pathsToDelete) {
                val targetEntry = target[path] ?: continue
                val desiredEntry = source[path]
                val replacementRoot = desiredEntry?.takeIf { it.directory != targetEntry.directory }
                val operation = SyncOperation(
                    kind = SyncOperationKind.DELETE,
                    side = targetSide,
                    relativePath = path,
                    sourceSide = sourceSide,
                    expectedSource = replacementRoot,
                    expectedTarget = targetEntry,
                    replacementSourcePath = replacementRoot?.let { path },
                    resolutionPreparation = true
                )
                operations += operation
                deleteKeys += targetSide to path
            }

            for (path in sourcePaths) {
                val desiredEntry = source.getValue(path)
                val targetEntry = target[path]
                val isDeletedBeforeCreate = (targetSide to path) in deleteKeys
                val targetAfterPreparation = if (isDeletedBeforeCreate) null else targetEntry
                when {
                    desiredEntry.directory && targetAfterPreparation == null -> operations += SyncOperation(
                        SyncOperationKind.CREATE_DIRECTORY, targetSide, path, sourceSide, desiredEntry, null
                    )
                    desiredEntry.directory -> Unit
                    desiredEntry != targetAfterPreparation -> operations += SyncOperation(
                        SyncOperationKind.COPY, targetSide, path, sourceSide, desiredEntry,
                        targetAfterPreparation
                    )
                }
            }
        }

        val ordered = operations.distinct().sortedWith(OPERATION_ORDER)
        val conflictList = emptyList<String>()
        val deletionApproval = ordered.any { it.kind == SyncOperationKind.DELETE } ||
            requiresDeletionApproval(ordered, baseline, left, right)
        val fingerprint = fingerprint(mode, left, right, baseline, ordered, conflictList, identity, resolution)
        return SyncPlan(ordered, conflictList, deletionApproval, fingerprint)
    }

    internal fun conflictRoots(conflicts: List<String>): List<String> {
        val conflictSet = conflicts.toSet()
        return conflictSet.sorted().filter { path ->
            var ancestor = parentPath(path)
            var hasConflictAncestor = false
            while (ancestor != null) {
                if (ancestor in conflictSet) {
                    hasConflictAncestor = true
                    break
                }
                ancestor = parentPath(ancestor)
            }
            !hasConflictAncestor
        }
    }

    private fun opposite(side: SyncSide): SyncSide =
        if (side == SyncSide.LEFT) SyncSide.RIGHT else SyncSide.LEFT

    private fun addCopy(
        operations: MutableList<SyncOperation>,
        sourceSide: SyncSide,
        path: String,
        source: SyncEntry,
        target: SyncEntry?
    ) {
        val targetSide = if (sourceSide == SyncSide.LEFT) SyncSide.RIGHT else SyncSide.LEFT
        if (source.directory) {
            if (target == null) {
                operations += SyncOperation(
                    SyncOperationKind.CREATE_DIRECTORY, targetSide, path, sourceSide, source, null
                )
            }
        } else if (source != target) {
            operations += SyncOperation(
                SyncOperationKind.COPY, targetSide, path, sourceSide, source, target
            )
        }
    }

    private fun addDelete(
        operations: MutableList<SyncOperation>,
        side: SyncSide,
        path: String,
        target: SyncEntry
    ) {
        val sourceSide = if (side == SyncSide.LEFT) SyncSide.RIGHT else SyncSide.LEFT
        operations += SyncOperation(SyncOperationKind.DELETE, side, path, sourceSide, null, target)
    }

    private fun requiresDeletionApproval(
        operations: List<SyncOperation>,
        baseline: Map<String, SyncEntry>,
        left: Map<String, SyncEntry>,
        right: Map<String, SyncEntry>
    ): Boolean {
        val deletes = operations.filter { it.kind == SyncOperationKind.DELETE }
        if (deletes.isEmpty()) return false
        if (deletes.size >= DELETE_ENTRY_THRESHOLD) return true
        val deletedFiles = deletes.asSequence()
            .filter { it.expectedTarget?.directory == false }
            .map { it.relativePath }
            .toSet()
            .size
        val previouslyManagedFiles = baseline.values.count { !it.directory }
        if (deletedFiles >= DELETE_FILE_THRESHOLD && previouslyManagedFiles > 0 &&
            deletedFiles * 4 >= previouslyManagedFiles
        ) return true
        return baseline.isNotEmpty() && (left.isEmpty() || right.isEmpty())
    }

    internal fun validateSnapshot(snapshot: Map<String, SyncEntry>, allowHistoryUncertain: Boolean = false) {
        snapshot.keys.forEach(::validateRelativePath)
        for ((path, entry) in snapshot) {
            var parent = parentPath(path)
            while (parent != null) {
                val ancestor = snapshot[parent]
                require(ancestor == null || ancestor.directory) {
                    "A file cannot be an ancestor of another path"
                }
                parent = parentPath(parent)
            }
            require(!entry.isUnknownHistory || allowHistoryUncertain) {
                "Unknown history entries are not valid in a live snapshot"
            }
            if (entry.isUnknownHistory) {
                require(entry.directory && entry.size == 0L &&
                    entry.digest == SyncEntry.UNKNOWN_HISTORY_DIGEST) {
                    "Unknown history entries must use the reserved marker"
                }
            } else {
                require(entry.directory || entry.digest.isNotEmpty()) { "File entries require a digest" }
                require(entry.size >= 0) { "Entry size cannot be negative" }
            }
        }
    }

    private fun hasUnknownHistoryAncestor(baseline: Map<String, SyncEntry>, path: String): Boolean {
        var candidate: String? = path
        while (candidate != null) {
            if (baseline[candidate]?.isUnknownHistory == true) return true
            candidate = parentPath(candidate)
        }
        return false
    }

    internal fun validateRelativePath(path: String) {
        require(path.isNotEmpty() && !path.startsWith('/') && !path.startsWith('\\')) {
            "Invalid sync path"
        }
        val segments = path.split('/')
        require(segments.all { segment ->
            segment.isNotEmpty() && segment != "." && segment != ".." &&
                '\\' !in segment && segment.none(Char::isISOControl)
        }) { "Invalid sync path" }
    }

    private fun parentPath(path: String): String? = path.substringBeforeLast('/', "").ifEmpty { null }

    internal fun isDescendant(path: String, parent: String): Boolean =
        path.length > parent.length && path.startsWith(parent) && path[parent.length] == '/'

    private fun fingerprint(
        mode: SyncMode,
        left: Map<String, SyncEntry>,
        right: Map<String, SyncEntry>,
        baseline: Map<String, SyncEntry>,
        operations: List<SyncOperation>,
        conflicts: List<String>,
        identity: String,
        resolution: SyncResolution? = null
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        DataOutputStream(DigestOutputStream(DISCARDING_OUTPUT_STREAM, digest)).use { output ->
            fun string(value: String) {
                val encoded = value.toByteArray(Charsets.UTF_8)
                output.writeInt(encoded.size)
                output.write(encoded)
            }
            fun snapshot(name: String, values: Map<String, SyncEntry>) {
                string(name)
                output.writeInt(values.size)
                for ((path, entry) in values.toSortedMap()) {
                    string(path)
                    entry(output, entry)
                }
            }
            string("material-files-sync-v2")
            string(identity)
            string(mode.name)
            snapshot("left", left)
            snapshot("right", right)
            snapshot("baseline", baseline)
            output.writeInt(operations.size)
            for (operation in operations) {
                string(operation.kind.name)
                string(operation.side.name)
                string(operation.relativePath)
                string(operation.sourceSide?.name.orEmpty())
                entry(output, operation.expectedSource)
                entry(output, operation.expectedTarget)
                string(operation.replacementSourcePath.orEmpty())
                output.writeBoolean(operation.resolutionPreparation)
            }
            output.writeInt(conflicts.size)
            conflicts.forEach(::string)
            output.writeBoolean(resolution != null)
            if (resolution != null) {
                string(resolution.comparisonFingerprint)
                string(resolution.mirrorSide?.name.orEmpty())
                output.writeInt(resolution.choices.size)
                for ((path, choice) in resolution.choices.toSortedMap()) {
                    string(path)
                    string(choice.name)
                }
            }
            val uncertainPaths = baseline.filterValues(SyncEntry::isUnknownHistory).keys.sorted()
            if (uncertainPaths.isNotEmpty()) {
                string("material-files-sync-unknown-history-v1")
                output.writeInt(uncertainPaths.size)
                uncertainPaths.forEach(::string)
            }
        }
        return digest.digest().toHexString().lowercase(Locale.ROOT)
    }

    private fun entry(output: DataOutputStream, value: SyncEntry?) {
        if (value == null) {
            output.writeBoolean(false)
        } else {
            output.writeBoolean(true)
            output.writeBoolean(value.directory)
            output.writeLong(value.size)
            val digest = value.digest.toByteArray(Charsets.UTF_8)
            output.writeInt(digest.size)
            output.write(digest)
        }
    }

    private val OPERATION_ORDER = compareBy<SyncOperation> {
        when {
            it.kind == SyncOperationKind.DELETE && it.resolutionPreparation -> 0
            it.kind == SyncOperationKind.CREATE_DIRECTORY -> 1
            it.kind == SyncOperationKind.COPY -> 2
            else -> 3
        }
    }.thenBy {
        when (it.kind) {
            SyncOperationKind.CREATE_DIRECTORY -> 0
            SyncOperationKind.COPY -> 1
            SyncOperationKind.DELETE -> 2
        }
    }.thenBy {
        if (it.kind == SyncOperationKind.DELETE) -it.relativePath.count { char -> char == '/' }
        else it.relativePath.count { char -> char == '/' }
    }.thenBy {
        if (it.kind == SyncOperationKind.DELETE) -it.relativePath.length else it.relativePath
    }.thenBy { it.side.name }

    private const val DELETE_ENTRY_THRESHOLD = 10
    private const val DELETE_FILE_THRESHOLD = 3

    private val DISCARDING_OUTPUT_STREAM = object : OutputStream() {
        override fun write(value: Int) = Unit
        override fun write(bytes: ByteArray, offset: Int, length: Int) = Unit
    }
}
