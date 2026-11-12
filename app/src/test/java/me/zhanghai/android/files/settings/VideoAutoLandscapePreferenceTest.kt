package me.zhanghai.android.files.settings

import android.app.Application
import android.os.Looper
import android.util.Xml
import androidx.appcompat.view.ContextThemeWrapper
import androidx.preference.PreferenceManager
import androidx.preference.SwitchPreferenceCompat
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.xmlpull.v1.XmlPullParser
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class VideoAutoLandscapePreferenceTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
        clearPreference()
    }

    @After
    fun tearDown() = clearPreference()

    @Test
    fun settingsExposeAnOffByDefaultSwitchAndPersistOptIn() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_MaterialFiles)
        assertFalse(Settings.VIDEO_AUTO_LANDSCAPE.value!!)
        var found = false
        context.resources.getXml(R.xml.settings).use { parser ->
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType != XmlPullParser.START_TAG) continue
                val keyId = parser.getAttributeResourceValue(ANDROID_NAMESPACE, "key", 0)
                if (keyId == 0 || context.getString(keyId) != KEY) continue
                assertEquals("SwitchPreferenceCompat", parser.name)
                val attributes = Xml.asAttributeSet(parser)
                val preference = SwitchPreferenceCompat(context, attributes)
                PreferenceManager(context).createPreferenceScreen(context).addPreference(preference)
                assertFalse(preference.isChecked)
                assertTrue(preference.title!!.isNotBlank())
                preference.isChecked = true
                assertTrue("Opt-in must be persisted", PreferenceManager.getDefaultSharedPreferences(context)
                    .getBoolean(KEY, false))
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(Settings.VIDEO_AUTO_LANDSCAPE.value!!)
                val restored = SwitchPreferenceCompat(context, attributes)
                PreferenceManager(context).createPreferenceScreen(context).addPreference(restored)
                assertTrue(restored.isChecked)
                found = true
            }
        }
        assertTrue("The media viewer settings must expose the switch", found)
    }

    private fun clearPreference() {
        PreferenceManager.getDefaultSharedPreferences(RuntimeEnvironment.getApplication())
            .edit().remove(KEY).commit()
    }

    private companion object {
        const val KEY = "video_auto_landscape"
        const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
    }
}
