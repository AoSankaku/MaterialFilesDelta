/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.settings

import android.app.Application
import android.util.Xml
import androidx.appcompat.view.ContextThemeWrapper
import androidx.preference.PreferenceManager
import androidx.preference.SeekBarPreference
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class WebDavParallelismPreferenceTest {
    // The app singleton can refer to a preceding Robolectric application's preferences.
    private val preferences
        get() = PreferenceManager.getDefaultSharedPreferences(RuntimeEnvironment.getApplication())

    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
        preferences.edit().remove(KEY).commit()
    }

    @After
    fun tearDown() {
        preferences.edit().remove(KEY).commit()
    }

    @Test
    fun settingsExposePersistentSliderWithDefaultFourAndBoundsOneToSixteen() {
        val context = ContextThemeWrapper(
            RuntimeEnvironment.getApplication(), R.style.Theme_MaterialFiles
        )
        context.resources.getXml(R.xml.settings).use { parser ->
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType != XmlPullParser.START_TAG) continue
                val keyId = parser.getAttributeResourceValue(ANDROID_NAMESPACE, "key", 0)
                if (keyId == 0 || context.getString(keyId) != KEY) continue
                assertEquals(SeekBarPreference::class.java.name, parser.name)
                val attributes = Xml.asAttributeSet(parser)
                val preference = SeekBarPreference(context, attributes)
                PreferenceManager(context).createPreferenceScreen(context).addPreference(preference)
                assertEquals(KEY, preference.key)
                assertTrue(preference.isPersistent)
                assertEquals(1, preference.min)
                assertEquals(16, preference.max)
                assertEquals(4, preference.value)
                assertTrue(preference.showSeekBarValue)
                assertTrue(preference.title!!.isNotBlank())
                assertTrue(preference.summary!!.isNotBlank())

                preference.value = 8
                assertEquals(8, preference.sharedPreferences!!.getInt(KEY, -1))
                assertEquals(8, preferences.getInt(KEY, -1))
                val reloaded = SeekBarPreference(context, attributes)
                PreferenceManager(context).createPreferenceScreen(context).addPreference(reloaded)
                assertEquals(8, reloaded.value)

                preference.value = 0
                assertEquals(1, preference.value)
                preference.value = Int.MAX_VALUE
                assertEquals(16, preference.value)
                return
            }
        }
        throw AssertionError("WebDAV parallelism must be configurable from Settings")
    }

    private companion object {
        const val KEY = "key_webdav_directory_parallelism"
        const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
    }
}
