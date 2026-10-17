/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.settings

import android.app.Application
import android.util.Xml
import androidx.appcompat.view.ContextThemeWrapper
import androidx.preference.PreferenceManager
import androidx.preference.SwitchPreferenceCompat
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class IconTapSelectionPreferenceTest {
    private val preferences
        get() = PreferenceManager.getDefaultSharedPreferences(RuntimeEnvironment.getApplication())

    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
        clearSettings()
    }

    @After
    fun tearDown() { clearSettings() }

    @Test
    fun settingsExposeFourIndependentSwitchesEnabledByDefaultAndPersistChanges() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_MaterialFiles)
        val found = mutableSetOf<String>()
        context.resources.getXml(R.xml.settings).use { parser ->
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType != XmlPullParser.START_TAG) continue
                val keyId = parser.getAttributeResourceValue(ANDROID_NAMESPACE, "key", 0)
                if (keyId == 0) continue
                val key = context.getString(keyId)
                if (key !in KEYS) continue
                assertTrue(parser.name in setOf("SwitchPreferenceCompat", SwitchPreferenceCompat::class.java.name))
                val attributes = Xml.asAttributeSet(parser)
                val preference = SwitchPreferenceCompat(context, attributes)
                PreferenceManager(context).createPreferenceScreen(context).addPreference(preference)
                assertTrue("$key must default to ON", preference.isChecked)
                assertTrue(preference.title!!.isNotBlank())
                preference.isChecked = false
                assertFalse(preferences.getBoolean(key, true))
                val reloaded = SwitchPreferenceCompat(context, attributes)
                PreferenceManager(context).createPreferenceScreen(context).addPreference(reloaded)
                assertFalse(reloaded.isChecked)
                found += key
            }
        }
        assertEquals("Each type must have its own reachable toggle", KEYS, found)
    }

    private fun clearSettings() {
        preferences.edit().apply { KEYS.forEach { remove(it) } }.commit()
    }

    private companion object {
        const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
        val KEYS = setOf(
            "key_file_list_select_images_on_icon_tap", "key_file_list_select_videos_on_icon_tap",
            "key_file_list_select_other_files_on_icon_tap", "key_file_list_select_folders_on_icon_tap"
        )
    }
}
