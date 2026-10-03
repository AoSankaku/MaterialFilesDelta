/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

/** Stable pane identities remain independent of their position in the switcher. */
data class FilePaneNavigation(
    val ids: List<Long> = listOf(0L),
    val selectedId: Long = ids.first(),
    val nextId: Long = (ids.maxOrNull() ?: -1L) + 1L
) {
    init {
        require(ids.isNotEmpty() && ids.distinct().size == ids.size)
        require(selectedId in ids && nextId > ids.max())
    }

    val selectedIndex: Int
        get() = ids.indexOf(selectedId)

    fun add(): FilePaneNavigation =
        copy(ids = ids + nextId, selectedId = nextId, nextId = nextId + 1)

    fun select(id: Long): FilePaneNavigation =
        if (id in ids) copy(selectedId = id) else this

    fun move(offset: Int): FilePaneNavigation =
        ids.getOrNull(selectedIndex + offset)?.let(::select) ?: this

    /** A leftward edge swipe creates the next pane only when no pane is already there. */
    fun shouldCreatePaneForSwipe(direction: Int): Boolean =
        direction == 1 && move(direction) == this

    fun close(id: Long): FilePaneNavigation {
        if (ids.size == 1 || id !in ids) {
            return this
        }
        val index = ids.indexOf(id)
        val remaining = ids.filterNot { it == id }
        val selectedId = if (selectedId == id) {
            remaining[index.coerceAtMost(remaining.lastIndex)]
        } else {
            selectedId
        }
        return copy(ids = remaining, selectedId = selectedId)
    }
}
