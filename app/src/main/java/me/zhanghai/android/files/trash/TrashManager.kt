/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.trash

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import java8.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.cryptomator.isRawVaultCiphertextPath

/** Process-wide entry point for the shared-storage trash. */
object TrashManager {
    private val store by lazy { TrashStore(application) }
    private val changeVersion = AtomicLong()
    private val mutableChanges = MutableLiveData(0L)

    val changes: LiveData<Long> = mutableChanges

    fun canTrash(path: Path): Boolean = store.canTrash(path)

    fun trash(path: Path): TrashEntry = mutate {
        store.trash(path, rawVault = path.isRawVaultCiphertextPath)
    }

    fun list(): List<TrashEntry> = store.list()

    fun listWithWarnings(): TrashListing = store.listWithWarnings()

    fun restore(id: String) = mutate { store.restore(id) }

    fun deletePermanently(id: String) = mutate { store.deletePermanently(id) }

    private inline fun <T> mutate(action: () -> T): T = try {
        action()
    } finally {
        mutableChanges.postValue(changeVersion.incrementAndGet())
    }
}
