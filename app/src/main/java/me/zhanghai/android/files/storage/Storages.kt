/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.storage

import me.zhanghai.android.files.provider.webdav.client.Authority
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.removeFirst
import me.zhanghai.android.files.util.valueCompat

object Storages {
    fun setFileSystemRootVisibility(storage: FileSystemRoot, isVisible: Boolean) {
        val oldStorages = Settings.STORAGES.valueCompat
        val rootIndex = oldStorages.indexOfFirst { it.id == storage.id }
        check(rootIndex != -1)
        val root = oldStorages[rootIndex] as FileSystemRoot
        val storages = oldStorages.toMutableList().apply {
            this[rootIndex] = root.copy(isVisible = isVisible)
        }
        Settings.STORAGES.putValue(storages)
        Settings.ROOT_STORAGE_VISIBILITY_OVERRIDDEN.putValue(true)
    }

    fun addOrReplace(storage: Storage) {
        val oldStorages = Settings.STORAGES.valueCompat
        ensureNoDuplicateWebDavAccount(storage, oldStorages)
        val storages = oldStorages.toMutableList().apply {
            val index = indexOfFirst { it.id == storage.id }
            if (index != -1) {
                this[index] = storage
            } else {
                this += storage
            }
        }
        Settings.STORAGES.putValue(storages)
    }

    fun replace(storage: Storage) {
        val oldStorages = Settings.STORAGES.valueCompat
        ensureNoDuplicateWebDavAccount(storage, oldStorages)
        val storages = oldStorages.toMutableList()
            .apply { this[indexOfFirst { it.id == storage.id }] = storage }
        Settings.STORAGES.putValue(storages)
    }

    fun checkNoDuplicateWebDavAccount(storage: Storage) {
        ensureNoDuplicateWebDavAccount(storage, Settings.STORAGES.valueCompat)
    }

    fun move(fromPosition: Int, toPosition: Int) {
        val bookmarkDirectories = Settings.STORAGES.valueCompat.toMutableList()
            .apply { add(toPosition, removeAt(fromPosition)) }
        Settings.STORAGES.putValue(bookmarkDirectories)
    }

    fun remove(storage: Storage) {
        val bookmarkDirectories = Settings.STORAGES.valueCompat.toMutableList()
            .apply { removeFirst { it.id == storage.id } }
        Settings.STORAGES.putValue(bookmarkDirectories)
    }
}

internal fun ensureNoDuplicateWebDavAccount(storage: Storage, storages: List<Storage>) {
    val authority: Authority
    val rejectExisting: (Storage) -> Boolean
    when (storage) {
        is NextcloudServer -> {
            authority = storage.authority
            rejectExisting = { it is WebDavServer || it is NextcloudServer }
        }
        is WebDavServer -> {
            authority = storage.authority
            rejectExisting = { it is NextcloudServer }
        }
        else -> return
    }
    if (storages.any { existing ->
            existing.id != storage.id && rejectExisting(existing) && when (existing) {
                is WebDavServer -> existing.authority == authority
                is NextcloudServer -> existing.authority == authority
                else -> false
            }
        }
    ) {
        throw DuplicateWebDavStorageException()
    }
}
