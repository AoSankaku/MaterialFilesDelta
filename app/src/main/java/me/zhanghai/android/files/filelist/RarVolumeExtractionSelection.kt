/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import java.util.Locale
import java8.nio.file.Path
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.provider.archive.archiver.RarArchiveVolumes

/** Keeps one selected member of each RAR volume family for archive extraction. */
internal fun Iterable<FileItem>.selectRarVolumesForExtraction(): List<FileItem> {
    val selectedVolumes = mutableMapOf<Path, SelectedVolume>()
    val lowestByFamily = mutableMapOf<RarVolumeFamily, FileItem>()
    for (file in this) {
        val name = file.path.fileName?.toString() ?: continue
        val parsed = RarArchiveVolumes.parseName(name) ?: continue
        val family = RarVolumeFamily(
            file.path.parent, parsed.baseName.lowercase(Locale.ROOT), parsed.scheme
        )
        selectedVolumes[file.path] = SelectedVolume(family, parsed.number)
        val currentLowest = lowestByFamily[family]
        if (currentLowest == null ||
            parsed.number < selectedVolumes.getValue(currentLowest.path).number) {
            lowestByFamily[family] = file
        }
    }
    return filter { file ->
        val selected = selectedVolumes[file.path] ?: return@filter true
        lowestByFamily[selected.family] == file
    }
}

private data class SelectedVolume(val family: RarVolumeFamily, val number: Int)

private data class RarVolumeFamily(
    val parent: Path?,
    val baseName: String,
    val scheme: RarArchiveVolumes.Scheme
)
