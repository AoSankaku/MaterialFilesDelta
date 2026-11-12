/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.os.Parcelable
import androidx.lifecycle.LiveData
import java8.nio.file.Path
import me.zhanghai.android.files.provider.archive.isArchivePath
import me.zhanghai.android.files.provider.archive.replaceArchiveSource

class TrailLiveData : LiveData<TrailData>() {
    fun saveState(currentState: Parcelable?): TrailData? = value?.snapshot(currentState)

    fun restoreState(trailData: TrailData) {
        value = trailData.snapshot()
    }

    fun saveScrollState(currentState: Parcelable?) {
        value?.saveScrollState(currentState)
    }

    fun navigateTo(lastState: Parcelable, path: Path) {
        val oldTrailData = value
        if (oldTrailData == null) {
            resetTo(path)
            return
        }
        value = oldTrailData.navigateTo(lastState, path)
    }

    fun resetTo(path: Path) {
        value = TrailData.of(path)
    }

    fun navigateUp(): Boolean {
        val oldTrailData = value ?: return false
        val trailData = oldTrailData.navigateUp() ?: return false
        value = trailData
        return true
    }

    fun reload() {
        value = value
    }

    internal fun replaceArchiveSource(
        source: Path, replacement: Path, currentState: Parcelable?,
        mapPath: (Path) -> Path = { it.replaceArchiveSource(source, replacement) }
    ) {
        val original = value ?: return
        val updated = original.replaceArchiveSource(source, replacement, currentState, mapPath)
        (original.trail + updated.trail).filter { it.isArchivePath }.mapNotNull { it.root }.distinct()
            .forEach(FileListCache::refresh)
        value = updated
    }
}
