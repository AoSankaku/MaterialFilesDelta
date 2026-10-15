/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import android.content.Context
import android.graphics.Rect
import android.text.Selection
import android.text.Spannable
import android.view.ContextThemeWrapper
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SyncTaskPathsTextViewTest {
    @Test fun remeasureDoesNotRevealUnchangedSelectionButNewSelectionDoes() {
        val fixture = Fixture()
        fixture.settleSelection()

        fixture.layout()
        fixture.paths.onPreDraw()
        assertEquals("Remeasuring unchanged paths should not pull them into view", 0,
            fixture.parent.rectangleRequests)

        Selection.setSelection(fixture.paths.text as Spannable, 0, 4)
        fixture.paths.onPreDraw()
        assertTrue("A new user selection should still be brought into view",
            fixture.parent.rectangleRequests > 0)
    }

    @Test fun changedTextAndWidthStillRevealSelection() {
        val fixture = Fixture()
        fixture.settleSelection()

        fixture.paths.text = "Different folder paths\nAnother folder"
        fixture.layout()
        fixture.paths.onPreDraw()
        assertTrue("Changed paths should retain TextView's normal visibility requests",
            fixture.parent.rectangleRequests > 0)
        fixture.parent.rectangleRequests = 0

        fixture.layout(width = 240)
        fixture.paths.onPreDraw()
        assertTrue("A width change should allow selection to be revealed again",
            fixture.parent.rectangleRequests > 0)
    }

    @Test fun stablePreDrawWhileLayoutIsPendingDoesNotDeferAScroll() {
        val fixture = Fixture()
        fixture.settleSelection()
        fixture.paths.requestLayout()

        fixture.paths.onPreDraw()
        fixture.layout()
        assertEquals("Stable pre-draw must not reserve a scroll for the next layout", 0,
            fixture.parent.rectangleRequests)
    }

    @Test fun explicitVisibilityRequestsStillReachParent() {
        val fixture = Fixture()
        fixture.settleSelection()

        assertTrue(fixture.paths.requestRectangleOnScreen(Rect(0, 0, 10, 10), true))
        assertEquals(1, fixture.parent.rectangleRequests)
        fixture.parent.rectangleRequests = 0

        fixture.paths.bringPointIntoView(fixture.paths.selectionEnd)
        assertTrue("Explicit cursor visibility requests must remain available",
            fixture.parent.rectangleRequests > 0)
    }

    @Test fun regainedFocusStillRevealsSelection() {
        val fixture = Fixture()
        fixture.settleSelection()
        val other = View(fixture.paths.context).apply { isFocusableInTouchMode = true }
        fixture.parent.addView(other)
        assertTrue(other.requestFocus())
        assertTrue(fixture.paths.requestFocus())
        fixture.parent.rectangleRequests = 0

        fixture.paths.onPreDraw()
        assertTrue("Returning focus to the paths should allow them to be revealed",
            fixture.parent.rectangleRequests > 0)
    }

    private class Fixture {
        private val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(),
            androidx.appcompat.R.style.Theme_AppCompat)
        val parent = RecordingParent(context)
        val paths = SyncTaskPathsTextView(context).apply {
            setTextIsSelectable(true)
            text = "Left: /folder/with/a/long/path\nRight: /another/folder/path"
            this@Fixture.parent.addView(this, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }

        fun settleSelection() {
            layout()
            assertTrue(paths.requestFocus())
            Selection.setSelection(paths.text as Spannable, paths.length() - 4, paths.length())
            paths.onPreDraw()
            assertTrue("The initial selection must request visibility", parent.rectangleRequests > 0)
            parent.rectangleRequests = 0
        }

        fun layout(width: Int = 320) {
            paths.forceLayout()
            parent.forceLayout()
            parent.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY))
            parent.layout(0, 0, width, 480)
            assertTrue("Selection visibility must be tested after layout", !paths.isLayoutRequested)
        }
    }

    private class RecordingParent(context: Context) : FrameLayout(context) {
        var rectangleRequests = 0

        override fun requestChildRectangleOnScreen(child: View, rectangle: Rect,
            immediate: Boolean): Boolean {
            rectangleRequests++
            return true
        }
    }
}
