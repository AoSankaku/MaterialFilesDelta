/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.settings

import android.app.Application
import android.os.Looper
import android.text.InputType
import android.view.ContextThemeWrapper
import android.widget.EditText
import androidx.preference.PreferenceManager
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.app.defaultSharedPreferences
import me.zhanghai.android.files.util.valueCompat
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class NamePrioritySymbolsPreferenceTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
        defaultSharedPreferences.edit().remove(preferenceKey()).commit()
    }

    @After
    fun tearDown() {
        defaultSharedPreferences.edit().remove(preferenceKey()).commit()
    }

    @Test
    fun editingPreferencePersistsSymbolsAndClearingRestoresUsualOrder() {
        val context = ContextThemeWrapper(
            RuntimeEnvironment.getApplication(), androidx.appcompat.R.style.Theme_AppCompat
        )
        val preference = NamePrioritySymbolsPreference(context).apply {
            key = preferenceKey()
            setDefaultValue("")
        }
        PreferenceManager(context).createPreferenceScreen(context).addPreference(preference)
        assertEquals("", Settings.FILE_LIST_NAME_PRIORITY_SYMBOLS.valueCompat)
        assertEquals(context.getString(R.string.settings_name_priority_symbols_empty), preference.summary)

        preference.text = ".🚀_"
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(".🚀_", defaultSharedPreferences.getString(preferenceKey(), ""))
        assertEquals(".🚀_", Settings.FILE_LIST_NAME_PRIORITY_SYMBOLS.valueCompat)
        assertEquals(".🚀_", preference.summary)
        val editor = EditText(context)
        preference.onBindEditTextListener!!.onBindEditText(editor)
        assertTrue(editor.inputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0)

        preference.text = ""
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("", Settings.FILE_LIST_NAME_PRIORITY_SYMBOLS.valueCompat)
        assertEquals(context.getString(R.string.settings_name_priority_symbols_empty), preference.summary)
    }

    @Test
    fun settingsScreenExposesThePersistedPreference() {
        val context = RuntimeEnvironment.getApplication()
        context.resources.getXml(R.xml.settings).use { parser ->
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG &&
                    parser.getAttributeResourceValue(ANDROID_NAMESPACE, "key", 0) ==
                    R.string.pref_key_file_list_name_priority_symbols
                ) {
                    assertEquals(NamePrioritySymbolsPreference::class.java.name, parser.name)
                    assertEquals(
                        R.string.settings_name_priority_symbols_title,
                        parser.getAttributeResourceValue(ANDROID_NAMESPACE, "title", 0)
                    )
                    return
                }
            }
        }
        throw AssertionError("The priority-symbol setting must be reachable from Settings")
    }

    private fun preferenceKey(): String = RuntimeEnvironment.getApplication()
        .getString(R.string.pref_key_file_list_name_priority_symbols)

    private companion object {
        const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
    }
}
