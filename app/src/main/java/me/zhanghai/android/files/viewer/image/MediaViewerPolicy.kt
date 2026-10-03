/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.image

import java8.nio.file.Path
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.asMimeTypeOrNull
import me.zhanghai.android.files.file.guessFromPath
import me.zhanghai.android.files.file.isImage
import me.zhanghai.android.files.file.isVideo

/** Decides whether a nearby file belongs in the current image/video pager. */
internal object MediaViewerPolicy {
    fun includes(candidate: MimeType, opened: MimeType, combineImagesAndVideos: Boolean): Boolean {
        val candidateIsImage = candidate.isImage
        val candidateIsVideo = candidate.isVideo
        if (!candidateIsImage && !candidateIsVideo) return false
        if (combineImagesAndVideos) return true
        return (opened.isImage && candidateIsImage) || (opened.isVideo && candidateIsVideo)
    }

    /** Resolves MIME types in the same order used to assemble the viewer's ordered path list. */
    fun mimeTypes(
        paths: List<Path>,
        listedMimeTypes: List<String>?,
        selectedPosition: Int,
        openedMimeType: String?
    ): Map<Path, MimeType> = buildMap {
        paths.forEachIndexed { index, path ->
            val listedMimeType = listedMimeTypes?.getOrNull(index)?.supportedMediaMimeTypeOrNull()
            val openedType = if (index == selectedPosition) {
                openedMimeType?.supportedMediaMimeTypeOrNull()
            } else {
                null
            }
            put(
                path,
                listedMimeType ?: openedType ?: MimeType.guessFromPath(path.toString())
            )
        }
    }

    private fun String.supportedMediaMimeTypeOrNull(): MimeType? =
        asMimeTypeOrNull()?.takeIf { it.isImage || it.isVideo }
}
