package me.zhanghai.android.files.terminal

import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [28])
class TerminalSettingsTest {
    @Test
    fun onlyEnabledExportedTermHereHandlersAreSupported() {
        val supported = activityInfo("terminal.app", "TerminalActivity.TermHere")
        val notTermHere = activityInfo("terminal.app", "terminal.app.MainActivity")
        val notExported = activityInfo("terminal.app", "terminal.app.TermHere").apply {
            exported = false
        }
        val disabledActivity = activityInfo("terminal.app", "terminal.app.TermHere").apply {
            enabled = false
        }
        val disabledApplication = activityInfo("terminal.app", "terminal.app.TermHere").apply {
            applicationInfo.enabled = false
        }

        assertTrue(TerminalSettings.isSupportedHandler(supported))
        assertFalse(TerminalSettings.isSupportedHandler(notTermHere))
        assertFalse(TerminalSettings.isSupportedHandler(notExported))
        assertFalse(TerminalSettings.isSupportedHandler(disabledActivity))
        assertFalse(TerminalSettings.isSupportedHandler(disabledApplication))
        assertFalse(
            TerminalSettings.isSupportedHandler(supported, permissionGranted = false)
        )
    }

    @Test
    fun selectedComponentMustMatchAnAvailableHandler() {
        val selected = TerminalHandler(
            ComponentName("terminal.app", "terminal.app.TermHere"), "Terminal"
        )
        val handlers = listOf(selected)

        assertEquals(
            selected,
            TerminalSettings.findSelectedHandler(selected.componentName.flattenToString(), handlers)
        )
        assertNull(TerminalSettings.findSelectedHandler(null, handlers))
        assertNull(TerminalSettings.findSelectedHandler("missing.app/.TermHere", handlers))
        assertNull(TerminalSettings.findSelectedHandler("broken-component", handlers))
    }

    private fun activityInfo(packageName: String, className: String) = ActivityInfo().apply {
        name = className
        this.packageName = packageName
        exported = true
        enabled = true
        applicationInfo = ApplicationInfo().apply {
            this.packageName = packageName
            enabled = true
        }
    }
}
