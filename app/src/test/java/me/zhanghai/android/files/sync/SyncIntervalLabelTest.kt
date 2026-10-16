/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SyncIntervalLabelTest {
    @Test fun displaysTheExactDurationWithEnglishPluralForms() {
        checkLabels(listOf(16 to "16 minutes", 61 to "1 hour 1 minute",
            67 to "1 hour 7 minutes", 180 to "3 hours", 4320 to "72 hours",
            10081 to "168 hours 1 minute"))
    }

    @Test
    @Config(qualifiers = "ja")
    fun displaysTheExactDurationInJapanese() {
        checkLabels(listOf(16 to "16分", 61 to "1時間1分", 67 to "1時間7分",
            180 to "3時間", 4320 to "72時間", 10081 to "168時間1分"))
    }

    private fun checkLabels(cases: List<Pair<Int, String>>) {
        val context = RuntimeEnvironment.getApplication()
        for ((minutes, expected) in cases) {
            assertEquals("$minutes minutes", expected, SyncIntervals.label(context, minutes))
        }
    }
}
