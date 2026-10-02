/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.ui

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.annotation.AttrRes

enum class PaneSwipeRegion {
    PANE,
    DRAWER
}

/** A touch target that turns horizontal swipes into file-pane navigation gestures. */
class FilePaneGestureLayout @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, @AttrRes defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {
    /** Called once on ACTION_DOWN, with coordinates local to this view. A null result ignores it. */
    var gestureRegion: ((x: Float, y: Float) -> PaneSwipeRegion?)? = null

    /** Receives a physical direction and whether a rightward swipe should open the drawer. */
    var onSwipe: ((direction: Int, openDrawer: Boolean) -> Unit)? = null

    private val swipeGesture = PaneSwipeGesture(
        touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat(),
        minimumSwipeDistance = 48f * resources.displayMetrics.density
    )
    private var isHandlingSwipe = false

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        swipeGesture.minimumSwipeDistance = maxOf(
            48f * resources.displayMetrics.density,
            width * MINIMUM_SWIPE_WIDTH_RATIO
        )
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        // Scrollable children commonly disallow interception as soon as they see a move. Keep the
        // request deferred until this gesture has been classified as vertical or has been ignored.
        if (event.actionMasked == MotionEvent.ACTION_MOVE && swipeGesture.isAxisUndecided) {
            super.requestDisallowInterceptTouchEvent(false)
        }
        return super.dispatchTouchEvent(event)
    }

    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        if (disallowIntercept && swipeGesture.isAxisUndecided) {
            return
        }
        super.requestDisallowInterceptTouchEvent(disallowIntercept)
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val region = gestureRegion?.invoke(event.x, event.y)
                swipeGesture.begin(event.x, event.y, region)
                // Keep an accepted stream if no child handles DOWN, so an empty part of the pane
                // can still finish a swipe. Excluded regions remain unhandled.
                isHandlingSwipe = region != null
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                val shouldIntercept = swipeGesture.move(event.x, event.y)
                isHandlingSwipe = isHandlingSwipe || shouldIntercept
                return shouldIntercept
            }
            MotionEvent.ACTION_UP -> {
                val shouldIntercept = swipeGesture.move(event.x, event.y)
                if (!shouldIntercept) {
                    swipeGesture.cancel()
                }
                isHandlingSwipe = isHandlingSwipe || shouldIntercept
                return shouldIntercept
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                swipeGesture.cancel()
                return false
            }
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val handled = isHandlingSwipe
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> swipeGesture.move(event.x, event.y)
            MotionEvent.ACTION_UP -> {
                swipeGesture.finish(event.x, event.y)?.let { (direction, openDrawer) ->
                    onSwipe?.invoke(direction, openDrawer)
                }
                swipeGesture.cancel()
                isHandlingSwipe = false
            }
            MotionEvent.ACTION_CANCEL -> {
                swipeGesture.cancel()
                isHandlingSwipe = false
            }
            MotionEvent.ACTION_POINTER_DOWN -> swipeGesture.cancel()
        }
        return handled
    }

    companion object {
        /** A physical rightward swipe; the host uses this to select the previous pane. */
        const val DIRECTION_PREVIOUS = -1

        /** A physical leftward swipe; the host uses this to select the next pane. */
        const val DIRECTION_NEXT = 1

        private const val MINIMUM_SWIPE_WIDTH_RATIO = 0.15f
    }
}

/** Pure touch-state classifier, kept independent of Android for focused unit tests. */
internal class PaneSwipeGesture(
    private val touchSlop: Float,
    var minimumSwipeDistance: Float
) {
    private enum class Axis { HORIZONTAL, VERTICAL }

    private var region: PaneSwipeRegion? = null
    private var downX = 0f
    private var downY = 0f
    private var axis: Axis? = null

    val isAxisUndecided: Boolean
        get() = region != null && axis == null

    fun begin(x: Float, y: Float, region: PaneSwipeRegion?) {
        this.region = region
        downX = x
        downY = y
        axis = null
    }

    /** Returns true after a horizontal gesture crosses touch slop; vertical intent stays locked. */
    fun move(x: Float, y: Float): Boolean {
        if (region == null) {
            return false
        }
        if (axis == null) {
            val distanceX = kotlin.math.abs(x - downX)
            val distanceY = kotlin.math.abs(y - downY)
            if (maxOf(distanceX, distanceY) > touchSlop) {
                axis = if (distanceX > distanceY) Axis.HORIZONTAL else Axis.VERTICAL
            }
        }
        return axis == Axis.HORIZONTAL
    }

    fun finish(x: Float, y: Float): Pair<Int, Boolean>? {
        val activeRegion = region
        val activeAxis = axis
        val distanceX = x - downX
        if (activeRegion == null || activeAxis != Axis.HORIZONTAL ||
            kotlin.math.abs(distanceX) < minimumSwipeDistance
        ) {
            return null
        }
        val direction = if (distanceX > 0) {
            FilePaneGestureLayout.DIRECTION_PREVIOUS
        } else {
            FilePaneGestureLayout.DIRECTION_NEXT
        }
        if (activeRegion == PaneSwipeRegion.DRAWER) {
            return if (direction == FilePaneGestureLayout.DIRECTION_PREVIOUS) {
                direction to true
            } else {
                null
            }
        }
        return direction to false
    }

    fun cancel() {
        region = null
        axis = null
    }
}
