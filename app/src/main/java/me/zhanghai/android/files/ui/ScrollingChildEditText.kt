/*
 * Copyright (c) 2021 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.ui

import android.content.Context
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatEditText

class ScrollingChildEditText : AppCompatEditText {
    /** Prevents text from leaving a protected editor through copy/cut/share actions. */
    var blocksClipboardActions: Boolean = false

    constructor(context: Context) : super(context)

    constructor(context: Context, attrs: AttributeSet?) : super(context, attrs)

    constructor(context: Context, attrs: AttributeSet?, defStyleAttr: Int) : super(
        context, attrs, defStyleAttr
    )

    // onMeasure() calls registerForPreDraw() and onPreDraw() calls bringPointIntoView(), which
    // results in unwanted scroll when IME is toggled.
    override fun onPreDraw(): Boolean = true

    override fun onTextContextMenuItem(id: Int): Boolean {
        if (blocksClipboardActions && id in BLOCKED_CLIPBOARD_ACTIONS) return false
        return super.onTextContextMenuItem(id)
    }

    private companion object {
        val BLOCKED_CLIPBOARD_ACTIONS = setOf(
            android.R.id.copy,
            android.R.id.cut,
            android.R.id.shareText
        )
    }
}
