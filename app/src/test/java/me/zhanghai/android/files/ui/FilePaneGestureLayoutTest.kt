/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.ui

import android.app.Application
import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.view.GravityCompat
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import androidx.drawerlayout.widget.DrawerLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class FilePaneGestureLayoutTest {
    @Test
    fun systemGestureEdgesDoNotStartPaneSwipes() {
        val (_, leftPane) = newPaneInWindow(left = 0)
        val (_, rightPane) = newPaneInWindow(left = 400)
        var classifications = 0
        var previews = 0
        var swipes = 0
        for (layout in listOf(leftPane, rightPane)) {
            layout.gestureRegion = { _, _ ->
                ++classifications
                PaneSwipeRegion.PANE
            }
            layout.onSwipeProgress = { _, _ -> ++previews }
            layout.onSwipe = { _, _ -> ++swipes }
        }

        // The left edge of the first pane and right edge of the second pane coincide with the
        // Android back gesture areas in the window, even though each pane is narrower than it.
        dispatch(leftPane, MotionEvent.ACTION_DOWN, 1f, 300f, 0)
        dispatch(leftPane, MotionEvent.ACTION_MOVE, 101f, 300f, 20)
        dispatch(leftPane, MotionEvent.ACTION_UP, 131f, 300f, 40)
        dispatch(rightPane, MotionEvent.ACTION_DOWN, 399f, 300f, 50)
        dispatch(rightPane, MotionEvent.ACTION_MOVE, 299f, 300f, 70)
        dispatch(rightPane, MotionEvent.ACTION_UP, 269f, 300f, 90)

        assertEquals(0, classifications)
        assertEquals(0, previews)
        assertEquals(0, swipes)
    }

    @Test
    fun systemGestureInsetsAreComparedInWindowCoordinatesForOffsetPane() {
        val (_, layout) = newPaneInWindow(left = 400)
        var result: Pair<Int, Boolean>? = null
        layout.onSwipe = { direction, openDrawer -> result = direction to openDrawer }

        // This is at the pane's left edge, but 400 px from the window's left system gesture edge.
        dispatch(layout, MotionEvent.ACTION_DOWN, 1f, 300f, 0)
        dispatch(layout, MotionEvent.ACTION_MOVE, 101f, 300f, 20)
        dispatch(layout, MotionEvent.ACTION_UP, 131f, 300f, 40)

        assertEquals(FilePaneGestureLayout.DIRECTION_PREVIOUS to false, result)
    }

    @Test
    fun missingSystemGestureInsetsKeepPaneEdgeSwipeBehavior() {
        val layout = newGestureLayout()
        layout.measure(exactly(400), exactly(600))
        layout.layout(0, 0, 400, 600)
        var result: Pair<Int, Boolean>? = null
        layout.onSwipe = { direction, openDrawer -> result = direction to openDrawer }

        dispatch(layout, MotionEvent.ACTION_DOWN, 1f, 300f, 0)
        dispatch(layout, MotionEvent.ACTION_MOVE, 101f, 300f, 20)
        dispatch(layout, MotionEvent.ACTION_UP, 131f, 300f, 40)

        assertEquals(FilePaneGestureLayout.DIRECTION_PREVIOUS to false, result)
    }

    @Test
    fun newPaneHintFollowsBoundaryDragAndDisappearsWhenGestureIsCancelled() {
        val layout = newGestureLayout()
        layout.addView(View(layout.context), ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        FilePaneGestureLayout::class.java.getDeclaredMethod("onFinishInflate")
            .apply { isAccessible = true }.invoke(layout)
        layout.measure(exactly(400), exactly(600))
        layout.layout(0, 0, 400, 600)
        val hint = layout.getChildAt(1)
        layout.onSwipeProgress = { distance, _ -> layout.setNewPanePreview(distance, "New pane") }
        layout.onSwipeCancelled = { }
        dispatch(layout, MotionEvent.ACTION_DOWN, 200f, 300f, 0)
        dispatch(layout, MotionEvent.ACTION_MOVE, 120f, 300f, 20)
        assertEquals(View.VISIBLE, hint.visibility)
        assertEquals(-80f, hint.translationX, 0f)
        dispatch(layout, MotionEvent.ACTION_CANCEL, 120f, 300f, 40)
        assertEquals(View.GONE, hint.visibility)
        assertEquals(0f, hint.translationX, 0f)
    }

    @Test
    fun horizontalSwipeInterceptsChildThatDisallowsInterception() {
        val layout = newGestureLayout()
        val child = DisallowInterceptView(layout.context)
        layout.addView(child, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        layout.measure(exactly(400), exactly(600))
        layout.layout(0, 0, 400, 600)
        var result: Pair<Int, Boolean>? = null
        layout.onSwipe = { direction, openDrawer -> result = direction to openDrawer }

        dispatch(layout, MotionEvent.ACTION_DOWN, 200f, 300f, 0)
        dispatch(layout, MotionEvent.ACTION_MOVE, 100f, 300f, 20)
        dispatch(layout, MotionEvent.ACTION_MOVE, 40f, 300f, 40)
        dispatch(layout, MotionEvent.ACTION_UP, 30f, 300f, 60)

        assertEquals(FilePaneGestureLayout.DIRECTION_NEXT to false, result)
        assertTrue(child.receivedCancel)
    }

    @Test
    fun verticalIntentKeepsTouchWithChild() {
        val layout = newGestureLayout()
        val child = DisallowInterceptView(layout.context)
        layout.addView(child, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        layout.measure(exactly(400), exactly(600))
        layout.layout(0, 0, 400, 600)
        var swipes = 0
        layout.onSwipe = { _, _ -> ++swipes }

        dispatch(layout, MotionEvent.ACTION_DOWN, 200f, 200f, 0)
        dispatch(layout, MotionEvent.ACTION_MOVE, 201f, 250f, 20)
        dispatch(layout, MotionEvent.ACTION_MOVE, 300f, 251f, 40)
        dispatch(layout, MotionEvent.ACTION_UP, 330f, 251f, 60)

        assertEquals(0, swipes)
        assertFalse(child.receivedCancel)
    }

    @Test
    fun nullRegionDoesNotInterceptChildTouch() {
        val layout = newGestureLayout().apply { gestureRegion = { _, _ -> null } }
        val child = DisallowInterceptView(layout.context, disallowOnDown = false)
        layout.addView(child, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        layout.measure(exactly(400), exactly(600))
        layout.layout(0, 0, 400, 600)
        var swipes = 0
        layout.onSwipe = { _, _ -> ++swipes }

        dispatch(layout, MotionEvent.ACTION_DOWN, 200f, 200f, 0)
        dispatch(layout, MotionEvent.ACTION_MOVE, 40f, 200f, 20)
        dispatch(layout, MotionEvent.ACTION_UP, 20f, 200f, 40)

        assertEquals(0, swipes)
        assertFalse(child.receivedCancel)
    }

    @Test
    fun paneRegionWithoutTouchChildCanFinishSwipe() {
        val layout = newGestureLayout()
        layout.measure(exactly(400), exactly(600))
        layout.layout(0, 0, 400, 600)
        var result: Pair<Int, Boolean>? = null
        layout.onSwipe = { direction, openDrawer -> result = direction to openDrawer }

        assertTrue(dispatch(layout, MotionEvent.ACTION_DOWN, 200f, 300f, 0))
        dispatch(layout, MotionEvent.ACTION_MOVE, 100f, 300f, 20)
        dispatch(layout, MotionEvent.ACTION_MOVE, 40f, 300f, 40)
        dispatch(layout, MotionEvent.ACTION_UP, 30f, 300f, 60)

        assertEquals(FilePaneGestureLayout.DIRECTION_NEXT to false, result)
    }

    @Test
    fun dragProgressTracksReversalAndShortReleaseSettlesBack() {
        val layout = newGestureLayout()
        val content = View(layout.context)
        layout.addView(content, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        layout.measure(exactly(400), exactly(600))
        layout.layout(0, 0, 400, 600)
        val progress = mutableListOf<Float>()
        var canceled = 0
        var ended = 0
        layout.onSwipeProgress = { distanceX, startTranslationX ->
            progress += distanceX
            layout.setPaneContentTranslation(startTranslationX + distanceX)
        }
        layout.onSwipeEnd = { _, _, _, _ ->
            ++ended
            true
        }
        layout.onSwipeCancelled = {
            ++canceled
            layout.setPaneContentTranslation(0f)
        }

        dispatch(layout, MotionEvent.ACTION_DOWN, 200f, 300f, 0)
        dispatch(layout, MotionEvent.ACTION_MOVE, 120f, 300f, 20)
        dispatch(layout, MotionEvent.ACTION_MOVE, 185f, 300f, 40)
        dispatch(layout, MotionEvent.ACTION_UP, 185f, 300f, 60)

        assertEquals(listOf(-80f, -15f), progress)
        assertEquals(1, canceled)
        assertEquals(0, ended)
        assertEquals(0f, content.translationX, 0f)
    }

    @Test
    fun acceptedPaneSwipeFinishesWithTheFingerDisplacement() {
        val layout = newGestureLayout()
        layout.addView(View(layout.context), ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        layout.measure(exactly(400), exactly(600))
        layout.layout(0, 0, 400, 600)
        layout.getChildAt(0).translationX = 60f
        var result: Triple<Int, Boolean, Float>? = null
        var canceled = 0
        layout.onSwipeEnd = { direction, openDrawer, distance, startTranslation ->
            assertEquals(60f, startTranslation, 0f)
            result = Triple(direction, openDrawer, distance)
            true
        }
        layout.onSwipeCancelled = { ++canceled }

        dispatch(layout, MotionEvent.ACTION_DOWN, 200f, 300f, 0)
        dispatch(layout, MotionEvent.ACTION_MOVE, 110f, 300f, 20)
        dispatch(layout, MotionEvent.ACTION_UP, 80f, 300f, 40)

        assertEquals(Triple(FilePaneGestureLayout.DIRECTION_NEXT, false, -120f), result)
        assertEquals(0, canceled)
    }

    @Test
    fun nullRegionWithoutTouchChildStaysUnhandled() {
        val layout = newGestureLayout().apply { gestureRegion = { _, _ -> null } }
        layout.measure(exactly(400), exactly(600))
        layout.layout(0, 0, 400, 600)

        assertFalse(dispatch(layout, MotionEvent.ACTION_DOWN, 200f, 300f, 0))
        assertFalse(dispatch(layout, MotionEvent.ACTION_MOVE, 40f, 300f, 20))
        assertFalse(dispatch(layout, MotionEvent.ACTION_UP, 20f, 300f, 40))
    }

    @Test
    fun closedDrawerDoesNotInterceptOrConsumeEdgeSwipe() {
        val drawer = newDrawerLayout()
        val down = event(MotionEvent.ACTION_DOWN, 0f, 100f, 0)
        try {
            assertFalse(drawer.onInterceptTouchEvent(down))
            assertFalse(drawer.onTouchEvent(down))
        } finally {
            down.recycle()
        }
    }

    @Test
    fun openDrawerRetainsDrawerLayoutTouchHandling() {
        val drawer = newDrawerLayout()
        drawer.openDrawer(GravityCompat.START, false)
        assertTrue(drawer.isDrawerVisible(GravityCompat.START))

        val down = event(MotionEvent.ACTION_DOWN, 300f, 100f, 0)
        try {
            assertTrue(drawer.onTouchEvent(down))
        } finally {
            down.recycle()
        }
    }

    @Test
    fun drawerClosingDuringDragReceivesReleaseAndNextClosedStreamIsGated() {
        val drawer = newDrawerLayout()
        drawer.openDrawer(GravityCompat.START, false)
        assertTrue(drawer.isDrawerVisible(GravityCompat.START))

        dispatchDrawer(drawer, MotionEvent.ACTION_DOWN, 120f, 300f, 0)
        dispatchDrawer(drawer, MotionEvent.ACTION_MOVE, -240f, 300f, 20)
        assertFalse(drawer.isDrawerVisible(GravityCompat.START))
        assertTrue(dispatchDrawer(drawer, MotionEvent.ACTION_UP, -240f, 300f, 40))

        dispatchDrawer(drawer, MotionEvent.ACTION_DOWN, 0f, 300f, 50)
        dispatchDrawer(drawer, MotionEvent.ACTION_MOVE, 180f, 300f, 70)
        dispatchDrawer(drawer, MotionEvent.ACTION_UP, 220f, 300f, 90)
        assertFalse(drawer.isDrawerVisible(GravityCompat.START))

        // A later programmatic open starts a fresh stream that is again handled by DrawerLayout.
        drawer.openDrawer(GravityCompat.START, false)
        assertTrue(drawer.isDrawerVisible(GravityCompat.START))
        assertTrue(dispatchDrawer(drawer, MotionEvent.ACTION_DOWN, 300f, 300f, 100))
        assertTrue(dispatchDrawer(drawer, MotionEvent.ACTION_UP, 300f, 300f, 120))
    }

    @Test
    fun drawerTouchCancellationIsDelegatedAfterDrawerCloses() {
        val drawer = newDrawerLayout()
        drawer.openDrawer(GravityCompat.START, false)
        dispatchDrawer(drawer, MotionEvent.ACTION_DOWN, 300f, 300f, 0)

        drawer.closeDrawer(GravityCompat.START, false)
        assertFalse(drawer.isDrawerVisible(GravityCompat.START))
        assertTrue(dispatchDrawer(drawer, MotionEvent.ACTION_CANCEL, 300f, 300f, 20))
    }

    private fun newGestureLayout() = FilePaneGestureLayout(context()).apply {
        gestureRegion = { _, _ -> PaneSwipeRegion.PANE }
    }

    private fun newDrawerLayout() = FilePaneDrawerLayout(context()).apply {
        addView(View(context()), DrawerLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val drawerView = View(context())
        addView(drawerView, DrawerLayout.LayoutParams(240, MATCH_PARENT).apply {
            gravity = GravityCompat.START
        })
        measure(exactly(400), exactly(600))
        layout(0, 0, 400, 600)
    }

    private fun newPaneInWindow(left: Int): Pair<FrameLayout, FilePaneGestureLayout> {
        val root = FrameLayout(context())
        val layout = newGestureLayout()
        root.addView(layout, FrameLayout.LayoutParams(400, 600).apply {
            leftMargin = left
        })
        root.measure(exactly(800), exactly(600))
        root.layout(0, 0, 800, 600)
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.systemGestures(), Insets.of(24, 0, 24, 0))
            .build()
        layout.dispatchApplyWindowInsets(checkNotNull(insets.toWindowInsets()))
        return root to layout
    }

    private fun context(): Context = RuntimeEnvironment.getApplication()

    private fun exactly(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)

    private fun dispatch(
        layout: FilePaneGestureLayout, action: Int, x: Float, y: Float, time: Long
    ): Boolean {
        val event = event(action, x, y, time)
        try {
            return layout.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun dispatchDrawer(
        layout: FilePaneDrawerLayout, action: Int, x: Float, y: Float, time: Long
    ): Boolean {
        val event = event(action, x, y, time)
        try {
            return layout.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun event(action: Int, x: Float, y: Float, time: Long) = MotionEvent.obtain(
        0, time, action, x, y, 0
    )

    private class DisallowInterceptView(
        context: Context, private val disallowOnDown: Boolean = true
    ) : View(context) {
        var receivedCancel = false

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                receivedCancel = true
            }
            if (event.actionMasked == MotionEvent.ACTION_DOWN && disallowOnDown) {
                parent.requestDisallowInterceptTouchEvent(true)
            }
            return true
        }
    }

    companion object {
        private const val MATCH_PARENT = ViewGroup.LayoutParams.MATCH_PARENT
    }
}
