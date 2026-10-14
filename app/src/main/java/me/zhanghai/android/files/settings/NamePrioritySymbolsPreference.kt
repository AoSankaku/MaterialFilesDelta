/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.settings

import android.content.Context
import android.text.InputType
import android.util.AttributeSet
import androidx.annotation.AttrRes
import androidx.annotation.StyleRes
import androidx.preference.EditTextPreference.OnBindEditTextListener
import com.takisoft.preferencex.EditTextPreference
import me.zhanghai.android.files.R

class NamePrioritySymbolsPreference : EditTextPreference {
    constructor(context: Context) : super(context)

    constructor(context: Context, attrs: AttributeSet?) : super(context, attrs)

    constructor(context: Context, attrs: AttributeSet?, @AttrRes defStyleAttr: Int) : super(
        context, attrs, defStyleAttr
    )

    constructor(
        context: Context,
        attrs: AttributeSet?,
        @AttrRes defStyleAttr: Int,
        @StyleRes defStyleRes: Int
    ) : super(context, attrs, defStyleAttr, defStyleRes)

    init {
        summaryProvider = SummaryProvider<EditTextPreference> { preference ->
            preference.text?.takeUnless { it.isBlank() }
                ?: context.getString(R.string.settings_name_priority_symbols_empty)
        }
        onBindEditTextListener = OnBindEditTextListener {
            it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            it.setSingleLine(true)
        }
    }
}
