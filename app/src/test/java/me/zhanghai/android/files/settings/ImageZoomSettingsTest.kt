package me.zhanghai.android.files.settings

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ImageZoomSettingsTest {
    @Before
    fun setUp() {
        val appField = Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application")
        appField.isAccessible = true
        appField.set(null, RuntimeEnvironment.getApplication())
    }

    @Test
    fun usesBoundedScreenRelativeScalesAndFallsBackForInvalidPreferences() {
        assertEquals(2f, ImageZoomSettings.parseMaximumScale("2"), 0f)
        assertEquals(32f, ImageZoomSettings.parseMaximumScale("32"), 0f)
        for (value in listOf(null, "", "invalid", "NaN", "Infinity", "-1", "0", "1", "33")) {
            assertEquals(8f, ImageZoomSettings.parseMaximumScale(value), 0f)
        }
    }
}
