/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.video

import android.view.Window
import androidx.annotation.MainThread
import androidx.lifecycle.ViewModel

/** Keeps the brightness adjustment across video pages and activity recreation. */
@MainThread
class VideoBrightnessSession : ViewModel() {
    internal var brightness: Float? = null
        private set
    private var activeOwner: Any? = null
    private var activeWindow: Window? = null
    private var originalScreenBrightness = -1f

    internal fun activate(owner: Any, window: Window?) {
        if (window == null || (activeOwner === owner && activeWindow === window)) return
        activeOwner?.let(::deactivate)
        activeOwner = owner
        activeWindow = window
        originalScreenBrightness = window.attributes.screenBrightness
        brightness?.let(::applyBrightness)
    }

    internal fun deactivate(owner: Any) {
        // A recycled or outgoing page must not restore the window owned by a newer page.
        if (activeOwner !== owner) return
        if (brightness != null) applyBrightness(originalScreenBrightness)
        activeOwner = null
        activeWindow = null
    }

    internal fun setBrightness(owner: Any, brightness: Float?) {
        if (activeOwner !== owner) return
        this.brightness = brightness
        applyBrightness(brightness ?: originalScreenBrightness)
    }

    internal fun clear() {
        activeOwner?.let(::deactivate)
        brightness = null
    }

    override fun onCleared() = clear()

    private fun applyBrightness(brightness: Float) {
        val window = activeWindow ?: return
        window.attributes = window.attributes.apply { screenBrightness = brightness }
    }
}
