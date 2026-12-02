/*
 * Copyright (c) 2026 Cryptomator vault integration contributors.
 */
package me.zhanghai.android.files.settings

import android.content.Context
import android.util.AttributeSet
import androidx.preference.ListPreference
import me.zhanghai.android.files.R
import me.zhanghai.android.files.cryptomator.AutoLockSettings
import me.zhanghai.android.files.util.showToast
import java.io.IOException

class CryptomatorAutoLockPreference(context: Context, attrs: AttributeSet?) : ListPreference(context, attrs) {
    init {
        isPersistent = false
        entries = AutoLockSettings.choices().map {
            if (it == AutoLockSettings.NO_BACKGROUND_TIMEOUT) {
                context.getString(R.string.cryptomator_auto_lock_disabled)
            } else {
                context.getString(R.string.cryptomator_auto_lock_seconds, it)
            }
        }.toTypedArray()
        entryValues = AutoLockSettings.choices().map(Int::toString).toTypedArray()
        value = AutoLockSettings(context).seconds().toString()
        summaryProvider = SummaryProvider<CryptomatorAutoLockPreference> {
            if (it.value == AutoLockSettings.NO_BACKGROUND_TIMEOUT.toString()) {
                context.getString(R.string.cryptomator_auto_lock_disabled_summary)
            } else {
                context.getString(R.string.cryptomator_auto_lock_summary, it.entry)
            }
        }
        setOnPreferenceChangeListener { _, newValue ->
            try {
                AutoLockSettings(context).setSeconds((newValue as String).toInt())
                true
            } catch (_: IOException) {
                context.showToast(R.string.cryptomator_auto_lock_save_failed)
                false
            }
        }
    }
}
