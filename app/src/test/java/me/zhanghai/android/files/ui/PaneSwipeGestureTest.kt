/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PaneSwipeGestureTest {
    @Test
    fun paneSwipesUsePhysicalDirections() {
        val gesture = newGesture()

        gesture.begin(100f, 100f, PaneSwipeRegion.PANE)
        assertTrue(gesture.move(70f, 101f))
        assertEquals(
            FilePaneGestureLayout.DIRECTION_NEXT to false,
            gesture.finish(40f, 101f)
        )

        gesture.begin(100f, 100f, PaneSwipeRegion.PANE)
        assertTrue(gesture.move(130f, 99f))
        assertEquals(
            FilePaneGestureLayout.DIRECTION_PREVIOUS to false,
            gesture.finish(160f, 99f)
        )
    }

    @Test
    fun drawerRegionOpensOnlyOnPhysicalRightSwipe() {
        val gesture = newGesture()

        gesture.begin(100f, 100f, PaneSwipeRegion.DRAWER)
        assertTrue(gesture.move(130f, 100f))
        assertEquals(
            FilePaneGestureLayout.DIRECTION_PREVIOUS to true,
            gesture.finish(160f, 100f)
        )

        gesture.begin(100f, 100f, PaneSwipeRegion.DRAWER)
        assertTrue(gesture.move(70f, 100f))
        assertNull(gesture.finish(40f, 100f))
    }

    @Test
    fun verticalIntentStaysLockedAndShortSwipeIsIgnored() {
        val gesture = newGesture()
        gesture.begin(100f, 100f, PaneSwipeRegion.PANE)

        assertFalse(gesture.move(101f, 120f))
        assertFalse(gesture.move(150f, 121f))
        assertNull(gesture.finish(170f, 121f))

        gesture.begin(100f, 100f, PaneSwipeRegion.PANE)
        assertTrue(gesture.move(90f, 100f))
        assertNull(gesture.finish(80f, 100f))
    }

    @Test
    fun ignoredAndCancelledGesturesDoNotNavigate() {
        val gesture = newGesture()

        gesture.begin(100f, 100f, null)
        assertFalse(gesture.move(40f, 100f))
        assertNull(gesture.finish(20f, 100f))

        gesture.begin(100f, 100f, PaneSwipeRegion.PANE)
        assertTrue(gesture.move(40f, 100f))
        gesture.cancel()
        assertNull(gesture.finish(20f, 100f))
    }

    @Test
    fun displacementFollowsTheFingerThroughReversalAndCancel() {
        val gesture = newGesture()
        gesture.begin(100f, 100f, PaneSwipeRegion.PANE)

        assertTrue(gesture.move(55f, 100f))
        assertEquals(-45f, gesture.displacement(55f), 0f)
        assertTrue(gesture.move(90f, 100f))
        assertEquals(-10f, gesture.displacement(90f), 0f)

        gesture.cancel()
        assertFalse(gesture.isHorizontal)
        assertNull(gesture.finish(90f, 100f))
    }

    @Test
    fun rightwardSwipeAtFirstPaneKeepsContentStationary() {
        for (distance in listOf(0f, 20f, 200f, 500f)) {
            assertEquals(0f, paneSwipePreviewTranslation(distance, 400, false, 40f), 0f)
        }
    }

    @Test
    fun newPaneBoundaryPreviewStillResists() {
        assertEquals(-4f, paneSwipePreviewTranslation(-20f, 400, false, 40f), 0f)
        assertEquals(-40f, paneSwipePreviewTranslation(-200f, 400, false, 40f), 0f)
    }

    @Test
    fun adjacentPanePreviewTracksWithinWidthInBothDirections() {
        assertEquals(200f, paneSwipePreviewTranslation(200f, 400, true, 40f), 0f)
        assertEquals(-200f, paneSwipePreviewTranslation(-200f, 400, true, 40f), 0f)
        assertEquals(400f, paneSwipePreviewTranslation(500f, 400, true, 40f), 0f)
        assertEquals(-400f, paneSwipePreviewTranslation(-500f, 400, true, 40f), 0f)
    }

    private fun newGesture() = PaneSwipeGesture(touchSlop = 8f, minimumSwipeDistance = 48f)
}
