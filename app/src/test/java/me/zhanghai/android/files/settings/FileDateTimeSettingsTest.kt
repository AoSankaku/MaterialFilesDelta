package me.zhanghai.android.files.settings

import android.app.Application
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class FileDateTimeSettingsTest {
    private val instant = Instant.parse("2026-10-03T04:05:00Z")
    private val zone = ZoneId.of("Asia/Tokyo")

    @Before
    fun setUp() {
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test
    fun explicitDateOrderAlwaysIncludesDateAndTime() {
        assertEquals("2026-10-03 13:05", format("yyyy-MM-dd", Locale.JAPAN))
        assertEquals("03/10/2026 13:05", format("dd/MM/yyyy", Locale.UK))
        assertEquals("10/03/2026 13:05", format("MM/dd/yyyy", Locale.US))
    }

    @Test
    fun defaultAndInvalidPreferencesFollowLanguageAndKeepTime() {
        val japanese = format("locale", Locale.JAPAN)
        val american = format("locale", Locale.US)
        assertTrue(japanese.contains("2026"))
        assertTrue(japanese.contains("13:05"))
        assertTrue(american.contains("Oct"))
        assertEquals(japanese, format("invalid", Locale.JAPAN))
        assertTrue(FileDateTimeSettings.format(instant, "yyyy-MM-dd", Locale.US, "h:mm a", zone)
            .contains("1:05"))
    }

    private fun format(style: String, locale: Locale): String =
        FileDateTimeSettings.format(instant, style, locale, "HH:mm", zone)
}
