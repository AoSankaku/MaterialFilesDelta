/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FilePaneNavigationTest {
    @Test
    fun createsManyPanesWithoutReusingClosedIdentities() {
        var panes = FilePaneNavigation()
        repeat(1000) { panes = panes.add() }
        assertEquals(1001, panes.ids.size)
        panes = panes.close(500).add()
        assertEquals(1001L, panes.selectedId)
        assertEquals(1001, panes.ids.size)
    }

    @Test
    fun closingSelectedPaneSelectsNearestSurvivor() {
        val panes = FilePaneNavigation(listOf(0, 1, 2), 1)
        assertEquals(2L, panes.close(1).selectedId)
        assertEquals(1L, panes.select(2).close(2).selectedId)
    }

    @Test
    fun closingAnotherPaneKeepsSelectedIdentity() {
        val panes = FilePaneNavigation(listOf(0, 1, 2), 2).close(0)
        assertEquals(2L, panes.selectedId)
        assertEquals(1, panes.selectedIndex)
    }

    @Test
    fun swipesDoNotWrapAtEitherEnd() {
        val panes = FilePaneNavigation().add()
        assertSame(panes, panes.move(1))
        assertEquals(0L, panes.move(-1).selectedId)
        assertEquals(0L, panes.move(-1).move(-1).selectedId)
    }

    @Test
    fun createsPaneOnlyForLeftwardSwipeAtRightmostPane() {
        val first = FilePaneNavigation()
        assertTrue(first.shouldCreatePaneForSwipe(1))
        assertFalse(first.shouldCreatePaneForSwipe(-1))

        val last = first.add()
        assertFalse(last.shouldCreatePaneForSwipe(-1))
        assertFalse(last.select(0).shouldCreatePaneForSwipe(1))
        assertTrue(last.shouldCreatePaneForSwipe(1))
    }

    @Test
    fun closingLastPaneAndUnknownIdsAreIgnored() {
        val panes = FilePaneNavigation()
        assertSame(panes, panes.close(0))
        assertSame(panes, panes.close(100))
        assertSame(panes, panes.select(100))
    }
}
