package me.zhanghai.android.files.cryptomator

import android.app.Application
import android.graphics.Bitmap
import me.zhanghai.android.files.settings.ImageZoomSettings
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ZoomImageViewTest {
    @Before
    fun setUp() {
        val appField = Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application")
        appField.isAccessible = true
        appField.set(null, RuntimeEnvironment.getApplication())
    }

    @Test
    fun vaultImagePinchIsCappedAtConfiguredMultipleOfFitSize() {
        for (limit in listOf(2f, 32f)) {
            ImageZoomSettings.MAXIMUM_SCALE.putValue(limit.toInt().toString())
            val view = ZoomImageView(RuntimeEnvironment.getApplication())
            view.layout(0, 0, 200, 100)
            view.setImage(Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888))
            try {
                val applyScale = ZoomImageView::class.java.getDeclaredMethod(
                    "applyScale", Float::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType, Float::class.javaPrimitiveType
                ).apply { isAccessible = true }
                applyScale.invoke(view, 100f, 100f, 50f)
                val scale = ZoomImageView::class.java.getDeclaredField("scale")
                    .apply { isAccessible = true }.getFloat(view)
                val fit = ZoomImageView::class.java.getDeclaredField("fitScale")
                    .apply { isAccessible = true }.getFloat(view)
                assertEquals(limit, scale / fit, 0.001f)
                applyScale.invoke(view, 0.0001f, 100f, 50f)
                assertEquals(fit, ZoomImageView::class.java.getDeclaredField("scale")
                    .apply { isAccessible = true }.getFloat(view), 0.001f)
            } finally {
                view.clearImage()
            }
        }
        ImageZoomSettings.MAXIMUM_SCALE.putValue("8")
    }
}
