/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.view.View
import android.widget.FrameLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28], qualifiers = "w600dp-h900dp")
class FilePaneGestureRegionsTest {
    private lateinit var controller: ActivityController<Activity>
    private lateinit var root: FrameLayout
    private lateinit var header: View
    private lateinit var fab: View
    private lateinit var content: View
    private lateinit var breadcrumb: View
    private lateinit var search: View

    @Before
    fun setUp() {
        controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val activity = controller.get()
        val outer = FrameLayout(activity)
        // Model a freeform window with a distinct screen origin, and a root inset inside it.
        root = object : FrameLayout(activity) {
            override fun getLocationOnScreen(location: IntArray) {
                super.getLocationOnScreen(location)
                location[0] += 100
                location[1] += 200
            }
        }
        outer.addView(root, FrameLayout.LayoutParams(400, 600).apply {
            leftMargin = 20
            topMargin = 40
        })
        header = addView(activity, 0, 0, 400, 56)
        content = addView(activity, 0, 56, 400, 544)
        breadcrumb = addView(activity, 0, 56, 400, 40)
        fab = addView(activity, 328, 520, 56, 56)
        search = addView(activity, 100, 0, 120, 56).apply { visibility = View.GONE }
        activity.setContentView(outer)
        outer.measure(exactly(500), exactly(700))
        outer.layout(0, 0, 500, 700)
    }

    @After
    fun tearDown() {
        controller.pause().stop().destroy()
    }

    @Test
    fun headerAndFabHeightOpenDrawerAcrossWindowOffsets() {
        assertEquals(PaneSwipeRegion.DRAWER, classify(200, 20))
        assertEquals(PaneSwipeRegion.DRAWER, classify(20, 535))
        assertEquals(PaneSwipeRegion.PANE, classify(200, 300))
    }

    @Test
    fun breadcrumbAndSearchTouchesRemainWithTheirControls() {
        assertNull(classify(200, 75))
        search.visibility = View.VISIBLE
        root.measure(exactly(400), exactly(600))
        root.layout(root.left, root.top, root.left + 400, root.top + 600)
        assertNull(classify(150, 20))
        assertEquals(PaneSwipeRegion.DRAWER, classify(250, 20))
    }

    @Test
    fun hiddenFabDoesNotReserveItsHeight() {
        fab.visibility = View.GONE
        assertEquals(PaneSwipeRegion.PANE, classify(20, 535))
    }

    @Test
    fun scrolledHeaderOnlyUsesItsRemainingVisibleHeight() {
        header.translationY = -40f
        assertEquals(PaneSwipeRegion.DRAWER, classify(200, 10))
        assertNull(classify(200, 30))
        assertEquals(PaneSwipeRegion.PANE, classify(200, 300))
    }

    private fun classify(x: Int, y: Int) = classifyFilePaneGesture(
        root, x.toFloat(), y.toFloat(), header, fab, content,
        listOf(breadcrumb, search), 16
    )

    private fun addView(context: Context, x: Int, y: Int, width: Int, height: Int): View =
        View(context).also {
            root.addView(it, FrameLayout.LayoutParams(width, height).apply {
                leftMargin = x
                topMargin = y
            })
        }

    private fun exactly(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
}
