/*
 * Copyright (c) 2020 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.content.Context
import java8.nio.file.Path
import java8.nio.file.Paths
import me.zhanghai.android.files.R
import me.zhanghai.android.files.compat.getDescriptionCompat
import me.zhanghai.android.files.compat.isPrimaryCompat
import me.zhanghai.android.files.compat.pathCompat
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.isSupportedArchive
import me.zhanghai.android.files.provider.archive.archiveFile
import me.zhanghai.android.files.provider.archive.isArchivePath
import me.zhanghai.android.files.provider.archive.archiver.RarArchiveVolumes
import me.zhanghai.android.files.provider.archive.DownloadZipNames
import me.zhanghai.android.files.provider.document.isDocumentPath
import me.zhanghai.android.files.provider.document.resolver.DocumentResolver
import me.zhanghai.android.files.provider.linux.isLinuxPath
import me.zhanghai.android.files.cryptomator.isCryptomatorPath
import me.zhanghai.android.files.cryptomator.cryptomatorVaultRoot
import me.zhanghai.android.files.cryptomator.isLockedCryptomatorPath
import me.zhanghai.android.files.cryptomator.isSolidExplorerPath
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.StorageVolumeListLiveData
import me.zhanghai.android.files.util.valueCompat

val Path.name: String
    get() = fileName?.toString() ?: when {
        isCryptomatorPath -> cryptomatorVaultRoot.fileName?.toString() ?: "/"
        isArchivePath -> archiveFile.fileName.toString()
        else -> "/"
    }

internal val Path.canRenameVaultEntry: Boolean
    get() = isCryptomatorPath && parent != null && !isLockedCryptomatorPath &&
        !isSolidExplorerPath && !fileSystem.isReadOnly

/** A label for the pane heading; file operations still use the actual path and name. */
fun Path.getStorageDisplayName(context: Context): String {
    if (!isLinuxPath || !Settings.FILE_LIST_USE_STORAGE_NAMES.valueCompat) return name
    val volume = StorageVolumeListLiveData.valueCompat.find { this == Paths.get(it.pathCompat) }
        ?: return name
    return if (volume.isPrimaryCompat) {
        context.getString(R.string.file_list_internal_storage_title)
    } else {
        volume.getDescriptionCompat(context).ifEmpty { name }
    }
}

fun Path.toUserFriendlyString(): String = when {
    isCryptomatorPath -> cryptomatorVaultRoot.toUserFriendlyString() + toString()
    isLinuxPath -> toFile().path
    else -> toUri().toString()
}

fun Path.isArchiveFile(mimeType: MimeType): Boolean =
    mimeType != MimeType.DIRECTORY && (
        mimeType.isSupportedArchive ||
            DownloadZipNames.completedNames(fileName?.toString().orEmpty()).isNotEmpty() ||
            fileName?.toString()?.let { RarArchiveVolumes.parseName(it) != null } == true
        )

val Path.isLocalPath: Boolean
    get() =
        isLinuxPath || (isDocumentPath && DocumentResolver.isLocal(this as DocumentResolver.Path))

val Path.isRemotePath: Boolean
    get() = !isLocalPath
