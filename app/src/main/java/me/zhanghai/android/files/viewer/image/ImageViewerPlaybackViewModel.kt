/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.image

import androidx.lifecycle.ViewModel
import java8.nio.file.Path
import me.zhanghai.android.files.viewer.video.VideoPlaybackSnapshot

/** Keep playback through rotation without persisting vault paths in saved instance state. */
internal class ImageViewerPlaybackViewModel : ViewModel() {
    var currentPath: Path? = null
    val snapshots = mutableMapOf<Path, VideoPlaybackSnapshot>()

    fun clear() {
        currentPath = null
        snapshots.clear()
    }
}
