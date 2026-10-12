/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.webdav

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import kotlin.ConsistentCopyVisibility

/** A validated, strong HTTP entity-tag, including its surrounding quotes. */
@ConsistentCopyVisibility
@Parcelize
internal data class StrongEntityTag private constructor(val rawValue: String) : Parcelable {
    companion object {
        fun parse(rawValue: String?): StrongEntityTag? {
            val value = rawValue ?: return null
            if (value.length < 2 || value.first() != '"' || value.last() != '"') return null
            if (value.substring(1, value.lastIndex).any { character ->
                    character.isISOControl() || character == '"' || character == ' ' ||
                        character !in '!'..'~' && character !in '\u0080'..'\u00ff'
                }
            ) {
                return null
            }
            return StrongEntityTag(value)
        }
    }
}
