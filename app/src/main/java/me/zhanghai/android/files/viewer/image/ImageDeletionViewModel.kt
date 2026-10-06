/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.image

import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import java8.nio.file.Path
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.filejob.FileJobService
import me.zhanghai.android.files.util.showToast

/** Retains job completion while the viewer's view is recreated during rotation. */
class ImageDeletionViewModel : ViewModel() {
    val completed = MutableLiveData<List<Path>>(emptyList())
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
            application.showToast(e.toString())
        }
    }

    fun acknowledge(paths: List<Path>) {
        completed.value = completed.value.orEmpty() - paths.toSet()
    }
}
