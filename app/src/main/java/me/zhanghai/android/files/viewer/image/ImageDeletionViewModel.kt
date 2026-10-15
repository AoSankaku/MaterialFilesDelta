/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.image

import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import java8.nio.file.Path
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.filejob.FileJobService

/** Retains job completion while the viewer's view is recreated during rotation. */
class ImageDeletionViewModel : ViewModel() {
    val completed = MutableLiveData<List<Path>>(emptyList())
    val failure = MutableLiveData<Throwable?>(null)
    private val pending = mutableSetOf<Path>()

    fun trash(path: Path) {
        if (!pending.add(path)) return
        try {
            FileJobService.trash(listOf(path), application) { successful ->
                pending.remove(path)
                completed.value = completed.value.orEmpty() + successful
            }
        } catch (e: Exception) {
            pending.remove(path)
            failure.value = e
        }
    }

    fun acknowledge(paths: List<Path>) {
        completed.value = completed.value.orEmpty() - paths.toSet()
    }

    fun acknowledgeFailure(error: Throwable) {
        if (failure.value === error) failure.value = null
    }
}
