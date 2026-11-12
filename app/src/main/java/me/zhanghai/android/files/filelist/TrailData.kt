/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.os.Parcelable
import java8.nio.file.Path
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.zhanghai.android.files.provider.archive.archiveFile
import me.zhanghai.android.files.provider.archive.isArchivePath
import me.zhanghai.android.files.provider.archive.replaceArchiveSource
import me.zhanghai.android.files.cryptomator.isCryptomatorPath
import me.zhanghai.android.files.cryptomator.cryptomatorVaultRoot
import me.zhanghai.android.files.util.ParcelableListParceler
import me.zhanghai.android.files.util.ParcelableState

@Parcelize
class TrailData private constructor(
    val trail: @WriteWith<ParcelableListParceler> List<Path>,
    private val states: MutableList<Parcelable?>,
    val currentIndex: Int
) : ParcelableState {
    internal fun isValid(): Boolean =
        trail.isNotEmpty() && (trail as List<*>).all { it is Path } &&
            currentIndex in trail.indices && states.size == trail.size &&
            (states as List<*>).all { it == null || it is Parcelable }

    fun navigateTo(lastState: Parcelable, path: Path): TrailData {
        val newTrail = createTrail(path)
        val newStates = mutableListOf<Parcelable?>()
        val newIndex = newTrail.size - 1
        var isPrefix = true
        for (index in newTrail.indices) {
            if (isPrefix && index < trail.size) {
                if (newTrail[index] == trail[index]) {
                    newStates.add(if (index != currentIndex) states[index] else lastState)
                } else {
                    isPrefix = false
                    newStates.add(null)
                }
            } else {
                newStates.add(null)
            }
        }
        if (isPrefix) {
            for (index in newTrail.size..<trail.size) {
                newTrail.add(trail[index])
                newStates.add(if (index != currentIndex) states[index] else lastState)
            }
        }
        return TrailData(newTrail, newStates, newIndex)
    }

    fun navigateUp(): TrailData? {
        if (currentIndex == 0) {
            return null
        }
        val newIndex = currentIndex - 1
        return TrailData(trail, states, newIndex)
    }

    val pendingState: Parcelable?
        get() = states.set(currentIndex, null)

    val currentPath: Path
        get() = trail[currentIndex]

    /** Returns an independent copy, optionally recording the visible list's current scroll state. */
    fun snapshot(currentState: Parcelable? = null): TrailData {
        val snapshotStates = states.toMutableList()
        if (currentState != null) {
            snapshotStates[currentIndex] = currentState
        }
        return TrailData(trail.toList(), snapshotStates, currentIndex)
    }

    /** Records the visible list's current scroll state without changing the trail or its index. */
    fun saveScrollState(currentState: Parcelable?) {
        if (currentState != null) {
            states[currentIndex] = currentState
        }
    }

    internal fun replaceArchiveSource(
        source: Path,
        replacement: Path,
        currentState: Parcelable?,
        mapPath: (Path) -> Path = { it.replaceArchiveSource(source, replacement) }
    ): TrailData {
        val newTrail = trail.map(mapPath)
        if (newTrail == trail) return this
        val newStates = states.toMutableList()
        if (currentState != null) newStates[currentIndex] = currentState
        return TrailData(newTrail, newStates, currentIndex)
    }

    companion object {
        fun of(path: Path): TrailData {
            val trail: List<Path> = createTrail(path)
            val states = MutableList<Parcelable?>(trail.size) { null }
            val index = trail.size - 1
            return TrailData(trail, states, index)
        }

        private fun createTrail(path: Path): MutableList<Path> {
            val vaultParent = if (path.isCryptomatorPath) path.cryptomatorVaultRoot.parent else null
            var path = path
            val trail = mutableListOf<Path>()
            val archiveFile = if (path.isArchivePath) path.archiveFile else null
            while (true) {
                trail.add(path)
                path = path.parent ?: break
            }
            trail.reverse()
            if (vaultParent != null) trail.addAll(0, createTrail(vaultParent))
            if (archiveFile != null) {
                val archiveFileParent = archiveFile.parent
                if (archiveFileParent != null) {
                    trail.addAll(0, createTrail(archiveFileParent))
                }
            }
            return trail
        }
    }
}
