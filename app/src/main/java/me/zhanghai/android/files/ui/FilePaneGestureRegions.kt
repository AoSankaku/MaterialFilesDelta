/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.ui

import android.graphics.Rect
import android.view.View

/** Classifies a swipe's starting point using the currently visible, clipped view bounds. */
internal fun classifyFilePaneGesture(
    root: View, x: Float, y: Float, header: View, fab: View, content: View,
    excludedViews: List<View>, fabTolerance: Int
): PaneSwipeRegion? {
    val location = IntArray(2)
    // getGlobalVisibleRect() uses window coordinates, including in split-screen/freeform windows.
    root.getLocationInWindow(location)
    val windowX = x.toInt() + location[0]
    val windowY = y.toInt() + location[1]

    fun visibleRect(view: View): Rect? =
        Rect().takeIf { view.isShown && view.getGlobalVisibleRect(it) }

    fun contains(view: View): Boolean =
        visibleRect(view)?.contains(windowX, windowY) == true

    if (excludedViews.any(::contains)) {
        return null
    }
    val headerBounds = visibleRect(header)
    if (headerBounds != null && windowY in headerBounds.top..<headerBounds.bottom) {
        return PaneSwipeRegion.DRAWER
    }
    val fabBounds = visibleRect(fab)
    if (fabBounds != null && windowY in
        (fabBounds.top - fabTolerance)..(fabBounds.bottom + fabTolerance)) {
        return PaneSwipeRegion.DRAWER
    }
    return if (contains(content)) PaneSwipeRegion.PANE else null
}
