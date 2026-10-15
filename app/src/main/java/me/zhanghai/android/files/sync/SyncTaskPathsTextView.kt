/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.content.Context
import android.graphics.Rect
import android.text.TextUtils
import android.util.AttributeSet
import com.google.android.material.textview.MaterialTextView

/** Selectable task paths that do not pull the detail screen back during stable redraws. */
class SyncTaskPathsTextView : MaterialTextView {
    // These callbacks can run from the superclass constructor, before property initializers.
    private var suppressStablePreDrawBringPoint = false
    private var hasPreDrawSnapshot = false
    private var previousText: String? = null
    private var previousSelectionStart = -1
    private var previousSelectionEnd = -1
    private var previousFocus = false
    private var previousWidth = 0

    constructor(context: Context) : super(context)

    constructor(context: Context, attrs: AttributeSet?) : super(context, attrs)

    constructor(context: Context, attrs: AttributeSet?, defStyleAttr: Int) : super(
        context, attrs, defStyleAttr
    )

    override fun onPreDraw(): Boolean {
        suppressStablePreDrawBringPoint = matchesPreviousPreDraw()
        return try {
            super.onPreDraw()
        } finally {
            suppressStablePreDrawBringPoint = false
            rememberCurrentPreDraw()
        }
    }

    override fun bringPointIntoView(offset: Int): Boolean {
        // TextView may defer this request until layout; suppressing only its rectangle request
        // still lets that deferred scroll run afterward.
        if (suppressStablePreDrawBringPoint && matchesPreviousPreDraw()) return false
        return super.bringPointIntoView(offset)
    }

    override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {
        invalidatePreDrawSnapshot()
        super.onTextChanged(text, start, before, count)
    }

    override fun onFocusChanged(focused: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        invalidatePreDrawSnapshot()
        super.onFocusChanged(focused, direction, previouslyFocusedRect)
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        if (width != oldWidth) invalidatePreDrawSnapshot()
        super.onSizeChanged(width, height, oldWidth, oldHeight)
    }

    private fun matchesPreviousPreDraw(): Boolean = hasPreDrawSnapshot &&
        previousWidth == width && previousFocus == isFocused &&
        previousSelectionStart == selectionStart && previousSelectionEnd == selectionEnd &&
        TextUtils.equals(previousText, text)

    private fun rememberCurrentPreDraw() {
        previousText = text?.toString()
        previousSelectionStart = selectionStart
        previousSelectionEnd = selectionEnd
        previousFocus = isFocused
        previousWidth = width
        hasPreDrawSnapshot = true
    }

    private fun invalidatePreDrawSnapshot() {
        hasPreDrawSnapshot = false
        previousText = null
    }
}
