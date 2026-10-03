/*
 * Copyright (c) 2026.
 * All Rights Reserved.
 */

package me.zhanghai.android.files.settings

import android.content.Context
import android.util.AttributeSet
import androidx.annotation.AttrRes
import androidx.annotation.StyleRes
import androidx.preference.ListPreference
import androidx.preference.Preference.SummaryProvider
import me.zhanghai.android.files.R
import me.zhanghai.android.files.terminal.TerminalSettings

class TerminalPreference : ListPreference {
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
        summaryProvider = SummaryProvider<TerminalPreference> { preference ->
            val configuredValue = preference.value?.takeIf(String::isNotEmpty)
            if (configuredValue == null) {
                context.getString(R.string.settings_terminal_summary)
            } else {
                TerminalSettings.availableHandlers(context).firstOrNull {
                    it.componentName.flattenToString() == configuredValue
                }?.label ?: context.getString(R.string.settings_terminal_summary)
            }
        }
    }

    override fun onClick() {
        updateHandlers()
        super.onClick()
    }

    private fun updateHandlers() {
        val handlers = TerminalSettings.availableHandlers(context)
        entries = buildList<CharSequence> {
            add(context.getString(R.string.none))
            handlers.forEach { handler ->
                val packageName = handler.componentName.packageName
                add("${handler.label} ($packageName)")
            }
        }.toTypedArray()
        entryValues = buildList<CharSequence> {
            add("")
            handlers.forEach { add(it.componentName.flattenToString()) }
        }.toTypedArray()

        val storedValue = value
        if (storedValue.isNullOrEmpty() || entryValues.none { it.toString() == storedValue }) {
            value = ""
        }
    }
}
