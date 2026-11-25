/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.IgnoredOnParcel
import me.zhanghai.android.files.util.ParcelableState
import me.zhanghai.android.files.cryptomator.CryptomatorSessions
import me.zhanghai.android.files.cryptomator.isCryptomatorContentPath
import me.zhanghai.android.files.cryptomator.isLockedCryptomatorPath
import me.zhanghai.android.files.cryptomator.lockedVaultLocation
import me.zhanghai.android.files.cryptomator.vaultLockNotice
import me.zhanghai.android.files.cryptomator.physicalVaultLocation
import me.zhanghai.android.files.cryptomator.vaultResumeDirectory
import me.zhanghai.android.files.file.FileItem

@Parcelize
class FileListSavedState(
    val trailData: TrailData,
    val isSearching: Boolean,
    val searchQuery: String,
    val isSearchViewExpanded: Boolean,
    val searchViewQuery: String,
    val selectedFiles: FileItemSet,
    val isStorageAccessRequested: Boolean,
    val isNotificationPermissionRequested: Boolean,
    val isShowingRecentFiles: Boolean = false,
    val recentLayoutState: android.os.Parcelable? = null,
    @IgnoredOnParcel val vaultLockReason: CryptomatorSessions.LockReason? = null
) : ParcelableState {
    @IgnoredOnParcel
    internal var vaultReopenLocation: VaultReopenLocation? = null
}

internal val FileListSavedState.containsCryptomatorState: Boolean
    get() = trailData.trail.any { it.isCryptomatorContentPath } ||
        selectedFiles.any { it.path.isCryptomatorContentPath }

internal fun FileListSavedState.withoutVaultDetails(): FileListSavedState {
    if (!containsCryptomatorState) return this
    val current = trailData.currentPath
    val safePath = current.vaultResumeDirectory()?.physicalVaultLocation ?: current
    return FileListSavedState(
        TrailData.of(safePath), false, "", false, "", FileItemSet(),
        isStorageAccessRequested, isNotificationPermissionRequested, isShowingRecentFiles
    )
}

internal fun FileListSavedState.isValid(): Boolean =
    trailData.isValid() && (selectedFiles as Set<*>).all { it is FileItem }

internal fun FileListSavedState.afterVaultLock(): FileListSavedState? {
    val current = trailData.currentPath
    val notice = current.vaultLockNotice()
    val lockedTrail = trailData.trail.lastOrNull { it.isLockedCryptomatorPath }
    if (notice == null && lockedTrail == null) return null
    val destination = notice?.first ?: current.lockedVaultLocation
    return FileListSavedState(
        TrailData.of(destination), false, "", false, "", FileItemSet(),
        isStorageAccessRequested, isNotificationPermissionRequested,
        vaultLockReason = notice?.second ?: vaultLockReason
    ).also {
        it.vaultReopenLocation = VaultReopenLocation.capture(
            if (notice != null) current else checkNotNull(lockedTrail), vaultReopenLocation
        )
    }
}
