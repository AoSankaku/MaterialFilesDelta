/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.ui

import android.app.Application
import androidx.activity.OnBackPressedCallback
import androidx.activity.OnBackPressedDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class DoubleBackToExitOnBackPressedCallbackTest {
    @Test
    fun firstBackWarnsAndSecondBackWithinWindowReachesDefaultBehavior() {
        val host = Host()
        host.back()
        assertEquals(1, host.warnings)
        assertEquals(0, host.exits)

        host.now = 1999
        host.back()
        assertEquals(1, host.warnings)
        assertEquals(1, host.exits)
        assertTrue(host.callback.isEnabled)
    }

    @Test
    fun expiredConfirmationRequiresAnotherWarning() {
        val host = Host()
        host.back()
        host.now = 2000
        host.back()
        assertEquals(2, host.warnings)
        assertEquals(0, host.exits)

        host.now = 2001
        host.back()
        assertEquals(1, host.exits)
    }

    @Test
    fun resettingAfterNavigationOrLeavingAppRequiresNewConfirmation() {
        val host = Host()
        host.back()
        host.callback.reset()
        host.now = 1
        host.back()
        assertEquals(2, host.warnings)
        assertEquals(0, host.exits)
    }

    @Test
    fun folderAndTransientUiCallbacksKeepPriority() {
        val host = Host()
        var navigations = 0
        val navigation = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                ++navigations
                isEnabled = false
            }
        }
        host.dispatcher.addCallback(navigation)
        host.back()
        assertEquals(1, navigations)
        assertEquals(0, host.warnings)
        assertEquals(0, host.exits)

        host.back()
        assertEquals(1, host.warnings)
        assertEquals(0, host.exits)
    }

    @Test
    fun disabledConfirmationAllowsPickerCancellationImmediately() {
        val host = Host()
        host.callback.isEnabled = false
        host.back()
        assertEquals(0, host.warnings)
        assertEquals(1, host.exits)
    }

    private class Host {
        var now = 0L
        var warnings = 0
        var exits = 0
        val dispatcher = OnBackPressedDispatcher { ++exits }
        val callback = DoubleBackToExitOnBackPressedCallback(
            showWarning = { ++warnings },
            onConfirmedBack = { dispatcher.onBackPressed() },
            clock = { now }
        )

        init {
            dispatcher.addCallback(callback)
        }

        fun back() = dispatcher.onBackPressed()
    }
}
