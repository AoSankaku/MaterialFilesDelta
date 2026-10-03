/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.settings

import android.content.Context
import android.text.format.DateFormat
import androidx.core.os.ConfigurationCompat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import me.zhanghai.android.files.R

object FileDateTimeSettings {
    val DATE_FORMAT: SettingLiveData<String> = StringSettingLiveData(
        R.string.pref_key_file_date_format, R.string.pref_default_value_file_date_format
    )

    private data class FormatterKey(val style: String?, val locale: Locale, val timePattern: String)
    private var cachedKey: FormatterKey? = null
    private var cachedFormatter: DateTimeFormatter? = null
    private val timePatterns = mutableMapOf<Pair<Locale, String>, String>()

    fun format(instant: Instant, context: Context): String {
        val locale = ConfigurationCompat.getLocales(context.resources.configuration)[0]
            ?: Locale.getDefault()
        val skeleton = if (DateFormat.is24HourFormat(context)) "Hm" else "hm"
        val timePattern = synchronized(timePatterns) {
            timePatterns.getOrPut(locale to skeleton) {
                DateFormat.getBestDateTimePattern(locale, skeleton)
            }
        }
        return format(instant, DATE_FORMAT.value, locale, timePattern, ZoneId.systemDefault())
    }

    @Synchronized
    internal fun format(
        instant: Instant, style: String?, locale: Locale, timePattern: String, zone: ZoneId
    ): String {
        val key = FormatterKey(style, locale, timePattern)
        val formatter = if (key == cachedKey) {
            checkNotNull(cachedFormatter)
        } else {
            val date = when (style) {
                "yyyy-MM-dd", "yyyy/MM/dd", "dd/MM/yyyy", "MM/dd/yyyy" ->
                    DateTimeFormatter.ofPattern(style, locale)
                else -> DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)
            }
            java.time.format.DateTimeFormatterBuilder().append(date).appendLiteral(' ')
                .appendPattern(timePattern).toFormatter(locale).also {
                    cachedKey = key
                    cachedFormatter = it
                }
        }
        return formatter.withZone(zone).format(instant)
    }
}
