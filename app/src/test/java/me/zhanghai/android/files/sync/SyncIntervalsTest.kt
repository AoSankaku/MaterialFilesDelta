/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import org.junit.Assert.assertEquals
import org.junit.Test

class SyncIntervalsTest {
    @Test fun parsesHoursAndMinutesWithoutRoundingOrClamping() {
        val cases = listOf(
            Triple("0", "15", 15),
            Triple("", "30", 30),
            Triple("1", "7", 67),
            Triple("72", "", 4320),
            Triple("168", "0", 10080),
            Triple(" 1 ", " 30 ", 90),
            Triple("35791394", "7", Int.MAX_VALUE)
        )
        for ((hours, minutes, expected) in cases) {
            assertEquals("$hours hours / $minutes minutes",
                SyncIntervalInput.Valid(expected), SyncIntervals.parse(hours, minutes))
        }
    }

    @Test fun reportsInvalidValuesWithoutOverflowingOrTreatingZeroAsManualOnly() {
        val cases = listOf(
            Triple("", "", SyncIntervalInput.Error.TOO_SHORT),
            Triple("0", "0", SyncIntervalInput.Error.TOO_SHORT),
            Triple("0", "14", SyncIntervalInput.Error.TOO_SHORT),
            Triple("1", "60", SyncIntervalInput.Error.MINUTES_RANGE),
            Triple("-1", "0", SyncIntervalInput.Error.INVALID_NUMBER),
            Triple("abc", "15", SyncIntervalInput.Error.INVALID_NUMBER),
            Triple("1.5", "0", SyncIntervalInput.Error.INVALID_NUMBER),
            Triple("1", "abc", SyncIntervalInput.Error.INVALID_NUMBER),
            Triple("35791394", "8", SyncIntervalInput.Error.TOO_LARGE),
            Triple(Long.MAX_VALUE.toString(), "0", SyncIntervalInput.Error.TOO_LARGE),
            Triple("9".repeat(100), "0", SyncIntervalInput.Error.TOO_LARGE)
        )
        for ((hours, minutes, expected) in cases) {
            assertEquals("$hours hours / $minutes minutes", expected,
                SyncIntervals.parse(hours, minutes))
        }
    }
}
