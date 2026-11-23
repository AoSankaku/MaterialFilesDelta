/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.settings

import androidx.core.content.res.ResourcesCompat
import java8.nio.file.Path
import me.zhanghai.android.files.R
import me.zhanghai.android.files.filelist.FileSortOptions
import me.zhanghai.android.files.filelist.FileViewType
import me.zhanghai.android.files.cryptomator.isCryptomatorPath
import me.zhanghai.android.files.cryptomator.physicalVaultLocation

object PathSettings {
    private const val NAME_SUFFIX = "path"

    @Suppress("UNCHECKED_CAST")
    fun getFileListViewType(path: Path): SettingLiveData<FileViewType?> =
        EnumSettingLiveData(
            NAME_SUFFIX, R.string.pref_key_file_list_view_type, path.preferencePathKey,
            ResourcesCompat.ID_NULL, FileViewType::class.java
        ) as SettingLiveData<FileViewType?>

    fun getFileListSortOptions(path: Path): SettingLiveData<FileSortOptions?> =
        ParcelValueSettingLiveData(
            NAME_SUFFIX, R.string.pref_key_file_list_sort_options, path.preferencePathKey, null,
            { value ->
                value == null || value is FileSortOptions
                    && value.by in FileSortOptions.By.values()
                    && value.order in FileSortOptions.Order.values()
            }
        )

    // Only the encrypted root may identify a persistent preference, never a decrypted subpath.
    private val Path.preferencePathKey: String
        get() = if (isCryptomatorPath) physicalVaultLocation.toUri().toString() else toString()
}
