/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.ui

import android.app.Application
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class PersistentBarLayoutTest {
    @Test
    fun delayedBottomBarShowSurvivesKeyboardResize() {
        val fixture = Fixture()
        fixture.layout(800)
        assertEquals(View.INVISIBLE, fixture.bar.visibility)

        // The picker is initialized after its first layout. Focusing the filename then reduces
        // the window height before the bottom bar's opening animation has finished.
        fixture.root.showBar(fixture.bar)
        fixture.layout(500)
        fixture.finishAnimation()

        assertEquals(View.VISIBLE, fixture.bar.visibility)
        assertEquals(500 - BAR_HEIGHT, fixture.bar.top)
        assertEquals(500, fixture.bar.bottom)
        assertEquals(500 - BAR_HEIGHT, fixture.content.height)
        assertTrue(fixture.root.isBarShown(fixture.bar))
    }

    @Test
    fun bottomBarHideSurvivesWindowResize() {
        val fixture = Fixture()
        fixture.root.showBar(fixture.bar, animate = false)
        fixture.layout(500)

        fixture.root.hideBar(fixture.bar)
        fixture.layout(800)
        fixture.finishAnimation()

        assertEquals(View.INVISIBLE, fixture.bar.visibility)
        assertEquals(800, fixture.bar.top)
        assertEquals(800, fixture.content.height)
    }

    @Test
    fun bottomBarShowSurvivesWrapContentRangeShrinkWithoutParentResize() {
        val fixture = WrapContentFixture(initialBottomPadding = 300)
        fixture.layout()
        assertEquals(356, fixture.bar.measuredHeight)

        fixture.root.showBar(fixture.bar)
        fixture.advanceAnimation()
        fixture.bar.setPadding(0, 0, 0, 0)
        fixture.layout()
        fixture.finishAnimation()

        assertEquals(View.VISIBLE, fixture.bar.visibility)
        assertEquals(800 - BAR_HEIGHT, fixture.bar.top)
        assertEquals(800, fixture.bar.bottom)
        assertEquals(800 - BAR_HEIGHT, fixture.content.height)
        assertTrue(fixture.root.isBarShown(fixture.bar))
    }

    @Test
    fun bottomBarShowSurvivesWrapContentRangeGrowthWithoutParentResize() {
        val fixture = WrapContentFixture(initialBottomPadding = 0)
        fixture.layout()
        fixture.root.showBar(fixture.bar)
        fixture.advanceAnimation()
        fixture.bar.setPadding(0, 0, 0, 300)
        fixture.layout()
        fixture.finishAnimation()

        assertEquals(356, fixture.bar.measuredHeight)
        assertEquals(View.VISIBLE, fixture.bar.visibility)
        assertEquals(800 - 356, fixture.bar.top)
        assertEquals(800, fixture.bar.bottom)
        assertEquals(800 - 356, fixture.content.height)
        assertTrue(fixture.root.isBarShown(fixture.bar))
    }

    @Test
    fun bottomBarHideSurvivesWrapContentRangeGrowthWithoutParentResize() {
        val fixture = WrapContentFixture(initialBottomPadding = 0)
        fixture.layout()
        fixture.root.showBar(fixture.bar, animate = false)
        fixture.layout()
        assertEquals(BAR_HEIGHT, fixture.bar.measuredHeight)

        fixture.root.hideBar(fixture.bar)
        fixture.advanceAnimation()
        fixture.bar.setPadding(0, 0, 0, 300)
        fixture.layout()
        fixture.finishAnimation()

        assertEquals(356, fixture.bar.measuredHeight)
        assertEquals(View.INVISIBLE, fixture.bar.visibility)
        assertEquals(800, fixture.bar.top)
        assertEquals(800, fixture.content.height)
        assertFalse(fixture.root.isBarShown(fixture.bar))
    }

    private class Fixture {
        private val context = RuntimeEnvironment.getApplication()
        val root = PersistentBarLayout(context)
        val content = View(context).also {
            root.addView(it, PersistentBarLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            ))
        }
        val bar = View(context).also {
            root.addView(it, PersistentBarLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, BAR_HEIGHT, Gravity.BOTTOM
            ))
        }

        fun layout(height: Int) {
            root.measure(
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
            )
            root.layout(0, 0, 400, height)
        }

        fun finishAnimation() {
            repeat(40) {
                advanceAnimation()
            }
        }

        fun advanceAnimation() {
            ShadowSystemClock.advanceBy(Duration.ofMillis(16))
            root.computeScroll()
        }
    }

    private class WrapContentFixture(initialBottomPadding: Int) {
        private val context = RuntimeEnvironment.getApplication()
        val root = PersistentBarLayout(context)
        val content = View(context).also {
            root.addView(it, PersistentBarLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            ))
        }
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, initialBottomPadding)
            addView(View(context), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, BAR_HEIGHT
            ))
        }.also {
            root.addView(it, PersistentBarLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ))
        }

        fun layout() {
            root.measure(
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY)
            )
            root.layout(0, 0, 400, 800)
        }

        fun finishAnimation() {
            repeat(40) {
                advanceAnimation()
            }
        }

        fun advanceAnimation() {
            ShadowSystemClock.advanceBy(Duration.ofMillis(16))
            root.computeScroll()
        }
    }

    companion object {
        private const val BAR_HEIGHT = 56
    }
}
