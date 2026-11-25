/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.IgnoredOnParcel
import me.zhanghai.android.files.util.ParcelableState
import me.zhanghai.android.files.cryptomator.CryptomatorSessions
import me.zhanghai.android.files.cryptomator.isCryptomatorPath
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
) : ParcelableState

internal val FileListSavedState.containsCryptomatorState: Boolean
    get() = trailData.trail.any { it.isCryptomatorPath } || selectedFiles.any { it.path.isCryptomatorPath }

internal fun FileListSavedState.isValid(): Boolean =
    trailData.isValid() && (selectedFiles as Set<*>).all { it is FileItem }
