/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.image

/** Finds neighboring video entries while skipping images in a mixed media gallery. */
internal object VideoNavigationPolicy {
    fun findPosition(itemCount: Int, fromPosition: Int, direction: Int, isVideo: (Int) -> Boolean): Int? {
        if (direction != -1 && direction != 1) return null
        var position = fromPosition + direction
        while (position in 0 until itemCount) {
            if (isVideo(position)) return position
            position += direction
        }
        return null
    }
}
