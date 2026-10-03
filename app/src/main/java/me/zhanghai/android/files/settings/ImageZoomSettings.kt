/* Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com> */

package me.zhanghai.android.files.settings

import me.zhanghai.android.files.R

object ImageZoomSettings {
    val MAXIMUM_SCALE: SettingLiveData<String> = StringSettingLiveData(
        R.string.pref_key_image_maximum_scale, R.string.pref_default_value_image_maximum_scale
    )

    @JvmStatic
    fun maximumScale(): Float = parseMaximumScale(MAXIMUM_SCALE.value)

    internal fun parseMaximumScale(value: String?): Float {
        val scale = value?.toFloatOrNull() ?: return DEFAULT_MAXIMUM_SCALE
        return if (scale.isFinite() && scale in 2f..32f) scale else DEFAULT_MAXIMUM_SCALE
    }

    private const val DEFAULT_MAXIMUM_SCALE = 8f
}
