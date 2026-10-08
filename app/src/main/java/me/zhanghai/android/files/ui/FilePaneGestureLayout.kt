/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import androidx.annotation.AttrRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.getColorByAttr
import me.zhanghai.android.files.util.valueCompat

enum class PaneSwipeRegion {
    PANE,
    DRAWER
}

internal fun paneSwipePreviewTranslation(
    distanceX: Float, paneWidth: Int, canMove: Boolean, resistancePixels: Float
): Float = if (canMove) {
    distanceX.coerceIn(-paneWidth.coerceAtLeast(1).toFloat(), paneWidth.coerceAtLeast(1).toFloat())
} else if (distanceX > 0f) {
    // A rightward swipe at the first pane opens the drawer without moving the pane.
    0f
} else {
    (distanceX * BOUNDARY_RESISTANCE).coerceIn(-resistancePixels, resistancePixels)
}

private const val BOUNDARY_RESISTANCE = 0.2f

/** A touch target that turns horizontal swipes into file-pane navigation gestures. */
class FilePaneGestureLayout @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, @AttrRes defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {
    /** Called once on ACTION_DOWN, with coordinates local to this view. A null result ignores it. */
    var gestureRegion: ((x: Float, y: Float) -> PaneSwipeRegion?)? = null

    /** Receives a physical direction and whether a rightward swipe should open the drawer. */
    var onSwipe: ((direction: Int, openDrawer: Boolean) -> Unit)? = null

    /** Receives continuous physical displacement after a horizontal pane swipe is classified. */
    var onSwipeProgress: ((distanceX: Float, startTranslationX: Float) -> Unit)? = null

    /** Returns true when the host accepted the gesture and will finish the pane transition. */
    var onSwipeEnd: ((direction: Int, openDrawer: Boolean, distanceX: Float,
        startTranslationX: Float) -> Boolean)? = null

    /** Called after a canceled, short, or rejected gesture so the current pane can settle back. */
    var onSwipeCancelled: (() -> Unit)? = null

    private val swipeGesture = PaneSwipeGesture(
        touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat(),
        minimumSwipeDistance = 48f * resources.displayMetrics.density
    )
    private var isHandlingSwipe = false
    private var lastReportedDisplacement: Float? = null
    private var settleAnimator: ValueAnimator? = null
    private var swipeStartTranslationX = 0f
    private var hasSettledCurrentGesture = false
    private var newPaneHint: TextView? = null

    override fun onFinishInflate() {
        super.onFinishInflate()
        if (newPaneHint == null) {
            newPaneHint = TextView(context).apply {
                val density = resources.displayMetrics.density
                val surfaceColor =
                    context.getColorByAttr(com.google.android.material.R.attr.colorSurface)
                val primaryColor = context.getColorByAttr(androidx.appcompat.R.attr.colorPrimary)
                val onSurfaceColor =
                    context.getColorByAttr(com.google.android.material.R.attr.colorOnSurface)
                gravity = Gravity.CENTER_VERTICAL
                textSize = 14f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(onSurfaceColor)
                val icon = ContextCompat.getDrawable(
                    context, me.zhanghai.android.files.R.drawable.add_icon_white_24dp
                )!!.mutate().apply {
                    val size = (20 * density).toInt()
                    setBounds(0, 0, size, size)
                    DrawableCompat.setTint(this, onSurfaceColor)
                }
                setCompoundDrawablesRelative(icon, null, null, null)
                compoundDrawablePadding = (8 * density).toInt()
                setPadding(
                    (16 * density).toInt(), (12 * density).toInt(),
                    (16 * density).toInt(), (12 * density).toInt()
                )
                background = (ContextCompat.getDrawable(
                    context, me.zhanghai.android.files.R.drawable.file_pane_swipe_hint_background
                )!!.mutate() as GradientDrawable).apply {
                    // Keep the fill opaque and the outline visible even on dark and black themes.
                    setColor(ColorUtils.blendARGB(surfaceColor, primaryColor, 0.16f))
                    setStroke(
                        density.toInt().coerceAtLeast(1),
                        ColorUtils.blendARGB(surfaceColor, onSurfaceColor, 0.32f)
                    )
                }
                elevation = 4 * density
                visibility = GONE
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(newPaneHint, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                marginEnd = (16 * resources.displayMetrics.density).toInt()
            })
        }
    }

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
                val region = if (isInSystemBackGestureInset(event.x)) {
                    null
                } else {
                    gestureRegion?.invoke(event.x, event.y)
                }
                swipeGesture.begin(event.x, event.y, region)
                lastReportedDisplacement = null
                swipeStartTranslationX = if (region == PaneSwipeRegion.PANE) {
                    settleAnimator?.cancel()
                    settleAnimator = null
                    getChildAt(0)?.translationX ?: 0f
                } else 0f
                hasSettledCurrentGesture = false
                // Keep an accepted stream if no child handles DOWN, so an empty part of the pane
                // can still finish a swipe. Excluded regions remain unhandled.
                isHandlingSwipe = region != null
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                val shouldIntercept = swipeGesture.move(event.x, event.y)
                if (shouldIntercept) reportSwipeProgress(swipeGesture.displacement(event.x))
                isHandlingSwipe = isHandlingSwipe || shouldIntercept
                return shouldIntercept
            }
            MotionEvent.ACTION_UP -> {
                val shouldIntercept = swipeGesture.move(event.x, event.y)
                if (!shouldIntercept) {
                    val activeRegion = swipeGesture.region
                    swipeGesture.cancel()
                    if (activeRegion == PaneSwipeRegion.PANE) settleCurrentGesture()
                } else {
                    reportSwipeProgress(swipeGesture.displacement(event.x))
                }
                isHandlingSwipe = isHandlingSwipe || shouldIntercept
                return shouldIntercept
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                cancelSwipe()
                return false
            }
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val handled = isHandlingSwipe
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (swipeGesture.move(event.x, event.y)) {
                    reportSwipeProgress(swipeGesture.displacement(event.x))
                }
            }
            MotionEvent.ACTION_UP -> {
                val activeRegion = swipeGesture.region
                val displacement = swipeGesture.displacement(event.x)
                val result = swipeGesture.finish(event.x, event.y)
                val accepted = if (result != null) {
                    val (direction, openDrawer) = result
                    val finish = onSwipeEnd
                    if (finish != null) {
                        finish(direction, openDrawer, displacement, swipeStartTranslationX)
                    } else {
                        onSwipe?.invoke(direction, openDrawer)
                        false
                    }
                } else {
                    false
                }
                setNewPanePreview(0f, "")
                swipeGesture.cancel()
                isHandlingSwipe = false
                lastReportedDisplacement = null
                if (!accepted && activeRegion == PaneSwipeRegion.PANE) settleCurrentGesture()
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> cancelSwipe()
        }
        return handled
    }

    /** Translates the content child while keeping this touch-coordinate surface stationary. */
    fun setPaneContentTranslation(distanceX: Float) {
        val content = getChildAt(0) ?: return
        settleAnimator?.cancel()
        settleAnimator = null
        content.translationX = distanceX
    }

    /** Animate a canceled or rejected drag back to its resting position. */
    fun settlePaneContent() {
        val content = getChildAt(0) ?: return
        setNewPanePreview(0f, "")
        animatePaneContent(content, content.translationX, 0f, SETTLE_DURATION_MILLIS)
    }

    /** Shows the right-edge New pane affordance while a leftward boundary swipe is in progress. */
    fun setNewPanePreview(distanceX: Float, label: String) {
        val hint = newPaneHint ?: return
        if (distanceX >= 0f || label.isEmpty()) {
            hint.visibility = GONE
            hint.translationX = 0f
            hint.alpha = 1f
            return
        }
        hint.text = label
        hint.visibility = VISIBLE
        hint.translationX = distanceX.coerceAtLeast(-width.toFloat())
        hint.alpha = (kotlin.math.abs(distanceX) / swipeGesture.minimumSwipeDistance).coerceIn(0f, 1f)
    }

    /** Place a newly selected pane at the distance left by the finger and settle it home. */
    fun settleIncomingPane(distanceX: Float, paneWidth: Int) {
        val content = getChildAt(0) ?: return
        content.translationX = distanceX
        val fraction = (kotlin.math.abs(distanceX) / paneWidth.coerceAtLeast(1)).coerceIn(0f, 1f)
        animatePaneContent(content, distanceX, 0f, (SETTLE_DURATION_MILLIS * fraction).toLong())
    }

    override fun onDetachedFromWindow() {
        settleAnimator?.cancel()
        settleAnimator = null
        getChildAt(0)?.translationX = 0f
        swipeGesture.cancel()
        isHandlingSwipe = false
        lastReportedDisplacement = null
        swipeStartTranslationX = 0f
        hasSettledCurrentGesture = false
        super.onDetachedFromWindow()
    }

    /** Release host closures when the owning Fragment permanently destroys this view. */
    fun clearGestureCallbacks() {
        gestureRegion = null
        onSwipe = null
        onSwipeProgress = null
        onSwipeEnd = null
        onSwipeCancelled = null
    }

    private fun reportSwipeProgress(distanceX: Float) {
        if (distanceX == lastReportedDisplacement) return
        lastReportedDisplacement = distanceX
        if (swipeGesture.region == PaneSwipeRegion.PANE) {
            onSwipeProgress?.invoke(distanceX, swipeStartTranslationX)
        }
    }

    private fun cancelSwipe() {
        val hadPaneSwipe = swipeGesture.region == PaneSwipeRegion.PANE &&
            (isHandlingSwipe || swipeGesture.isHorizontal)
        swipeGesture.cancel()
        isHandlingSwipe = false
        lastReportedDisplacement = null
        setNewPanePreview(0f, "")
        if (hadPaneSwipe) settleCurrentGesture()
    }

    private fun settleCurrentGesture() {
        if (hasSettledCurrentGesture) return
        hasSettledCurrentGesture = true
        onSwipeCancelled?.invoke() ?: settlePaneContent()
    }

    private fun isInSystemBackGestureInset(x: Float): Boolean {
        val windowInsets = ViewCompat.getRootWindowInsets(this) ?: return false
        val systemGestures = windowInsets.getInsets(WindowInsetsCompat.Type.systemGestures())
        if (systemGestures.left == 0 && systemGestures.right == 0) return false

        val root = rootView
        if (root.width == 0) return false
        val viewLocation = IntArray(2)
        val rootLocation = IntArray(2)
        getLocationInWindow(viewLocation)
        root.getLocationInWindow(rootLocation)
        val xInRoot = viewLocation[0] + x - rootLocation[0]
        return xInRoot < systemGestures.left || xInRoot >= root.width - systemGestures.right
    }

    private fun animatePaneContent(
        content: android.view.View, from: Float, to: Float, durationMillis: Long
    ) {
        settleAnimator?.cancel()
        if (!Settings.FILE_LIST_ANIMATION.valueCompat || durationMillis == 0L) {
            content.translationX = to
            settleAnimator = null
            return
        }
        val animator = ValueAnimator.ofFloat(from, to).apply {
            duration = durationMillis
            interpolator = DecelerateInterpolator()
            addUpdateListener { content.translationX = it.animatedValue as Float }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (settleAnimator === animation) settleAnimator = null
                }
            })
        }
        settleAnimator = animator
        animator.start()
    }

    companion object {
        /** A physical rightward swipe; the host uses this to select the previous pane. */
        const val DIRECTION_PREVIOUS = -1

        /** A physical leftward swipe; the host uses this to select the next pane. */
        const val DIRECTION_NEXT = 1

        private const val MINIMUM_SWIPE_WIDTH_RATIO = 0.15f
        private const val SETTLE_DURATION_MILLIS = 240L
    }
}

/** Pure touch-state classifier, kept independent of Android for focused unit tests. */
internal class PaneSwipeGesture(
    private val touchSlop: Float,
    var minimumSwipeDistance: Float
) {
    private enum class Axis { HORIZONTAL, VERTICAL }

    private var downX = 0f
    private var downY = 0f
    private var axis: Axis? = null
    var region: PaneSwipeRegion? = null
        private set

    val isAxisUndecided: Boolean
        get() = region != null && axis == null

    val isHorizontal: Boolean
        get() = region != null && axis == Axis.HORIZONTAL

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

    fun displacement(x: Float): Float = x - downX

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
