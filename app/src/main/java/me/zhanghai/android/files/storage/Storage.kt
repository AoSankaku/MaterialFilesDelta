/*
 * Copyright (c) 2020 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.storage

import android.content.Context
import android.content.Intent
import android.os.Parcelable
import androidx.annotation.DrawableRes
import com.topjohnwu.superuser.Shell
import java8.nio.file.Path
import me.zhanghai.android.files.R
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.takeIfNotEmpty
import me.zhanghai.android.files.util.valueCompat

abstract class Storage : Parcelable {
    abstract val id: Long

    open val iconRes: Int
        @DrawableRes
        get() = R.drawable.directory_icon_white_24dp

    abstract val customName: String?

    abstract fun getDefaultName(context: Context): String

    fun getName(context: Context): String = customName?.takeIfNotEmpty() ?: getDefaultName(context)

    abstract val description: String

    abstract val path: Path?

    open val linuxPath: String? = null

    open val isVisible: Boolean = true

    open fun createIntent(): Intent? = null

    abstract fun createEditIntent(): Intent
}

fun Storage.isVisibleInNavigation(): Boolean = when (this) {
    is FileSystemRoot -> isVisibleInNavigation(
        Shell.isAppGrantedRoot(),
        Settings.ROOT_STORAGE_VISIBILITY_OVERRIDDEN.valueCompat
    )
    else -> isVisible
}

internal fun Storage.isVisibleInNavigation(
    isAppGrantedRoot: Boolean?,
    visibilityOverridden: Boolean
): Boolean = when (this) {
    is FileSystemRoot -> isFileSystemRootVisible(isVisible, visibilityOverridden, isAppGrantedRoot)
    else -> isVisible
}

internal fun isFileSystemRootVisible(
    storedIsVisible: Boolean,
    visibilityOverridden: Boolean,
    isAppGrantedRoot: Boolean?
): Boolean = storedIsVisible && (visibilityOverridden || isAppGrantedRoot != false)
