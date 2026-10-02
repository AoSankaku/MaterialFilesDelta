/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.ui

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.WindowInsets
import android.widget.FrameLayout
import androidx.annotation.AttrRes
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout

/** DrawerLayout that only handles swipe gestures while a drawer is already visible. */
class FilePaneDrawerLayout @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, @AttrRes defStyleAttr: Int = 0
) : DrawerLayout(context, attrs, defStyleAttr) {
    private var isDrawerTouchStreamActive = false

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            isDrawerTouchStreamActive = hasVisibleDrawer()
        }
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP ||
            event.actionMasked == MotionEvent.ACTION_CANCEL
        ) {
            isDrawerTouchStreamActive = false
        }
        return handled
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean =
        if (shouldHandleTouchEvent()) super.onInterceptTouchEvent(event) else false

    override fun onTouchEvent(event: MotionEvent): Boolean =
        if (shouldHandleTouchEvent()) super.onTouchEvent(event) else false

    private fun shouldHandleTouchEvent(): Boolean = isDrawerTouchStreamActive || hasVisibleDrawer()

    private fun hasVisibleDrawer(): Boolean =
        isDrawerVisible(GravityCompat.START) || isDrawerVisible(GravityCompat.END)
}

/** Content frame that leaves system-window inset dispatch to the existing parent layout. */
class IgnoreFitsSystemWindowsDrawerContentLayout @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, @AttrRes defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {
    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets = insets
}
