package me.zhanghai.android.files.ui

import android.app.Application
import android.content.ClipboardManager
import android.graphics.Rect
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.PreferenceManager
import androidx.core.view.ViewCompat
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.settings.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ErrorViewTest {
    class Host : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_MaterialFiles)
            super.onCreate(savedInstanceState)
        }
    }

    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        val appField = Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application")
        appField.isAccessible = true
        appField.set(null, RuntimeEnvironment.getApplication())
    }

    @After
    fun tearDown() {
        Settings.EXPAND_ERROR_DETAILS.putValue(false)
    }

    @Test
    fun absentPreferenceUsesCollapsedDefault() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val context = controller.get()
            val key = context.getString(R.string.pref_key_expand_error_details)
            PreferenceManager.getDefaultSharedPreferences(context).edit().remove(key).commit()

            assertFalse(Settings.EXPAND_ERROR_DETAILS.value == true)
            val view = ErrorView(context)
            view.showError(IllegalStateException("decoder stopped"))
            assertEquals(View.GONE, view.requireView<View>(R.id.error_details_text).visibility)
        }
    }

    @Test
    fun detailsAreCollapsedByDefaultAndCanBeExpandedAndCopied() {
        Settings.EXPAND_ERROR_DETAILS.putValue(false)
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val context = controller.get()
            val view = ErrorView(context)
            val error = IllegalStateException("decoder stopped at byte 17")
            view.showError(error, ErrorContext.FILE_OPERATION)

            assertEquals(View.VISIBLE, view.visibility)
            val description = ErrorMessages.describe(error, ErrorContext.FILE_OPERATION)
            assertEquals(context.getString(description.titleRes),
                view.requireView<TextView>(R.id.error_title).text.toString())
            assertEquals(context.getString(description.messageRes),
                view.requireView<TextView>(R.id.error_message).text.toString())
            val details = view.requireView<TextView>(R.id.error_details_text)
            val toggle = view.requireView<View>(R.id.error_details_toggle)
            assertEquals(View.GONE, details.visibility)
            assertEquals(context.getString(R.string.error_details_state_collapsed),
                ViewCompat.getStateDescription(toggle).toString())

            toggle.performClick()
            assertEquals(View.VISIBLE, details.visibility)
            assertEquals(context.getString(R.string.error_details_state_expanded),
                ViewCompat.getStateDescription(toggle).toString())
            val expectedDetails = ErrorMessages.details(error)
            assertEquals(expectedDetails, details.text.toString())

            view.requireView<View>(R.id.error_details_copy).performClick()
            assertEquals(expectedDetails, clipboardText(context))
        }
    }

    @Test
    fun enabledPreferenceStartsExpandedAndDetailsRemainCollapsible() {
        Settings.EXPAND_ERROR_DETAILS.putValue(true)
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val view = ErrorView(controller.get())
            view.showError(IllegalStateException("decoder stopped at byte 17"))
            val details = view.requireView<TextView>(R.id.error_details_text)
            val toggle = view.requireView<View>(R.id.error_details_toggle)

            assertEquals(View.VISIBLE, details.visibility)
            toggle.performClick()
            assertEquals(View.GONE, details.visibility)
        }
    }

    @Test
    fun showingAnotherErrorResetsExpansionAndCopyUsesCurrentDiagnostics() {
        Settings.EXPAND_ERROR_DETAILS.putValue(false)
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val context = controller.get()
            val view = ErrorView(context)
            val firstError = IllegalArgumentException("first decoder failure")
            val secondError = IllegalStateException("second decoder failure")
            view.showError(firstError)
            view.requireView<View>(R.id.error_details_toggle).performClick()
            assertEquals(View.VISIBLE, view.requireView<View>(R.id.error_details_text).visibility)

            view.showError(secondError)

            val details = view.requireView<TextView>(R.id.error_details_text)
            assertEquals(View.GONE, details.visibility)
            val expectedDetails = ErrorMessages.details(secondError)
            assertEquals(expectedDetails, details.text.toString())
            assertNotEquals(ErrorMessages.details(firstError), expectedDetails)

            view.requireView<View>(R.id.error_details_toggle).performClick()
            view.requireView<View>(R.id.error_details_copy).performClick()
            assertEquals(expectedDetails, clipboardText(context))
        }
    }

    @Test
    fun clearHidesAndErasesPreviouslyDisplayedError() {
        Settings.EXPAND_ERROR_DETAILS.putValue(true)
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val view = ErrorView(controller.get())
            view.showError(IllegalStateException("private diagnostic payload"))
            assertEquals(View.VISIBLE, view.visibility)

            view.clear()

            assertEquals(View.GONE, view.visibility)
            assertEquals("", view.requireView<TextView>(R.id.error_title).text.toString())
            assertEquals("", view.requireView<TextView>(R.id.error_message).text.toString())
            assertEquals("", view.requireView<TextView>(R.id.error_details_text).text.toString())
            assertEquals(View.GONE, view.requireView<View>(R.id.error_details_view).visibility)
        }
    }

    @Test
    fun missingThrowableShowsLocalizedUnavailableDetails() {
        Settings.EXPAND_ERROR_DETAILS.putValue(false)
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val view = ErrorView(controller.get())
            view.showError(null, ErrorContext.VIDEO)

            assertEquals(View.GONE, view.requireView<View>(R.id.error_details_text).visibility)
            view.requireView<View>(R.id.error_details_toggle).performClick()
            assertEquals(controller.get().getString(R.string.error_details_unavailable),
                view.requireView<TextView>(R.id.error_details_text).text.toString())
        }
    }

    @Test
    fun longDetailsAndCopyButtonRemainReachableInSmallViewport() {
        Settings.EXPAND_ERROR_DETAILS.putValue(true)
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val context = controller.get()
            val error = IllegalStateException("diagnostic detail ".repeat(100))
            val view = ErrorView(context)
            view.showError(error)
            val density = view.resources.displayMetrics.density
            val width = (320 * density + 0.5f).toInt()
            val height = (240 * density + 0.5f).toInt()
            view.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
            )
            view.layout(0, 0, width, height)

            val copyButton = view.requireView<View>(R.id.error_details_copy)
            val toggle = view.requireView<View>(R.id.error_details_toggle)
            val minimumTouchTarget = (48 * density + 0.5f).toInt()
            assertTrue(copyButton.minimumHeight >= minimumTouchTarget)
            assertTrue(toggle.minimumHeight >= minimumTouchTarget)
            assertTrue(view.getChildAt(0).height > view.height)

            view.scrollTo(0, view.getChildAt(0).height)
            assertTrue(view.scrollY > 0)
            val copyRect = Rect()
            copyButton.getDrawingRect(copyRect)
            view.offsetDescendantRectToMyCoords(copyButton, copyRect)
            copyRect.offset(-view.scrollX, -view.scrollY)
            assertTrue(copyRect.bottom > 0)
            assertTrue(copyRect.top < view.height)

            copyButton.performClick()
            assertEquals(ErrorMessages.details(error), clipboardText(context))

            view.showError(IllegalStateException("next error"))
            assertEquals(0, view.scrollY)
        }
    }

    private fun clipboardText(context: android.content.Context): String {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val clip = clipboard.primaryClip
        assertNotNull(clip)
        assertTrue(clip!!.itemCount > 0)
        return clip.getItemAt(0).coerceToText(context).toString()
    }

    private inline fun <reified T : View> ErrorView.requireView(id: Int): T {
        val found = findViewById<T>(id)
        assertNotNull("Missing view id $id", found)
        return found
    }
}
