package me.zhanghai.android.files.settings

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import me.zhanghai.android.files.R
import me.zhanghai.android.files.solidexplorer.SolidExplorerWriteSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class SolidExplorerWritePreferenceTest {
    @Test
    fun enablingRequiresWarningConfirmationAndDisablingTakesEffectImmediately() {
        val controller = Robolectric.buildActivity(Activity::class.java)
        val context = controller.get().apply { setTheme(R.style.Theme_MaterialFiles) }
        controller.setup()
        try {
            val settings = SolidExplorerWriteSettings.get(context)
            val preference = SolidExplorerWritePreference(context, null)
            assertFalse(preference.isChecked)

            preference.performClick()
            val warning = ShadowDialog.getLatestDialog() as AlertDialog
            assertEquals(
                context.getString(R.string.solid_explorer_write_warning),
                warning.findViewById<TextView>(android.R.id.message)?.text?.toString()
            )
            assertFalse(settings.isAllowed)
            warning.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(preference.isChecked)
            assertFalse(settings.isAllowed)

            preference.performClick()
            val confirmation = ShadowDialog.getLatestDialog() as AlertDialog
            confirmation.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(settings.isAllowed)
            assertTrue(preference.isChecked)

            preference.performClick()
            assertFalse(preference.isChecked)
            assertFalse(settings.isAllowed)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
