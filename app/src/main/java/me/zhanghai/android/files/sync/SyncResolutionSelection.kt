/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

/** A choice is local to this comparison; no side is selected implicitly. */
internal class SyncResolutionSelection(
    val comparison: SyncComparison,
    initial: SyncResolution? = null
) {
    val roots = comparison.conflictRoots
    private val mutableChoices = linkedMapOf<String, SyncSide>()
    val choices: Map<String, SyncSide> get() = mutableChoices
    var mirrorSide: SyncSide? = null
        private set

    init {
        if (initial?.comparisonFingerprint == comparison.originalPlanFingerprint) {
            mutableChoices.putAll(initial.choices.filterKeys { it in roots })
            mirrorSide = initial.mirrorSide
        }
    }

    fun choose(path: String, side: SyncSide) {
        require(path in roots)
        mutableChoices[path] = side
    }

    fun chooseFolder(path: String, side: SyncSide) {
        roots.filter { path.isEmpty() || it == path || SyncPlanner.isDescendant(it, path) }
            .forEach { mutableChoices[it] = side }
    }

    fun setMirror(side: SyncSide?) { mirrorSide = side }

    fun resolution(): SyncResolution? = when {
        mirrorSide != null -> SyncResolution(comparison.originalPlanFingerprint, mirrorSide = mirrorSide)
        roots.isNotEmpty() && roots.all { it in mutableChoices } ->
            SyncResolution(comparison.originalPlanFingerprint, mutableChoices.toMap())
        else -> null
    }
}

/** Precomputed off the UI thread, including folder counts for large comparisons. */
internal class SyncComparisonPresentation(val comparison: SyncComparison) {
    data class FolderSize(var files: Int = 0, var bytes: Long = 0)
    val differingPaths = (comparison.left.keys + comparison.right.keys).asSequence()
        .filter { comparison.left[it] != comparison.right[it] }.sorted().toList()
    private val folderSizes = mapOf(
        SyncSide.LEFT to sizes(comparison.left), SyncSide.RIGHT to sizes(comparison.right)
    )
    private val changedFolders = mapOf(
        SyncSide.LEFT to changedParents(comparison.left),
        SyncSide.RIGHT to changedParents(comparison.right)
    )

    fun hasChangedChildren(path: String, side: SyncSide): Boolean = path in changedFolders.getValue(side)

    fun folderSize(path: String, side: SyncSide): FolderSize =
        folderSizes.getValue(side)[path] ?: FolderSize()

    fun snapshot(side: SyncSide): Map<String, SyncEntry> =
        if (side == SyncSide.LEFT) comparison.left else comparison.right

    fun differencesUnder(path: String): List<String> {
        fun lowerBound(value: String): Int = differingPaths.binarySearch(value).let {
            if (it < 0) -it - 1 else it
        }
        return differingPaths.subList(lowerBound("$path/"), lowerBound("${path}0"))
    }

    private fun sizes(snapshot: Map<String, SyncEntry>): Map<String, FolderSize> {
        val result = mutableMapOf<String, FolderSize>()
        snapshot.forEach { (path, entry) ->
            if (!entry.directory) {
                var parent = path.substringBeforeLast('/', "")
                while (true) {
                    result.getOrPut(parent) { FolderSize() }.apply {
                        files++
                        bytes = if (Long.MAX_VALUE - bytes < entry.size) Long.MAX_VALUE else bytes + entry.size
                    }
                    if (parent.isEmpty()) break
                    parent = parent.substringBeforeLast('/', "")
                }
            }
        }
        return result
    }

    private fun changedParents(snapshot: Map<String, SyncEntry>): Set<String> = buildSet {
        (snapshot.keys + comparison.baseline.keys).forEach { path ->
            if (snapshot[path] == comparison.baseline[path]) return@forEach
            var parent = path.substringBeforeLast('/', "")
            while (parent.isNotEmpty()) {
                add(parent)
                parent = parent.substringBeforeLast('/', "")
            }
        }
    }
}
