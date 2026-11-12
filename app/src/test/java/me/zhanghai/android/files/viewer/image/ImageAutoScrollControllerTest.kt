/* Copyright (c) 2026 Material Files contributors. */
package me.zhanghai.android.files.viewer.image

import android.app.Application
import android.os.Handler
import android.os.Looper
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class ImageAutoScrollControllerTest {
    private val looper get() = shadowOf(Looper.getMainLooper())

    @Test fun waitsForTheFullChosenIntervalBeforeEachAdvance() {
        var pages = 0
        val controller = ImageAutoScrollController(Handler(Looper.getMainLooper()), { pages++; true })
        controller.start(2)
        looper.idleFor(1999, TimeUnit.MILLISECONDS)
        assertEquals(0, pages)
        looper.idleFor(1, TimeUnit.MILLISECONDS)
        assertEquals(1, pages)
        looper.idleFor(2, TimeUnit.SECONDS)
        assertEquals(2, pages)
        controller.stop()
    }

    @Test fun manualNavigationRestartsTheFullReadingInterval() {
        var pages = 0
        val controller = ImageAutoScrollController(Handler(Looper.getMainLooper()), { pages++; true })
        controller.start(3)
        looper.idleFor(2, TimeUnit.SECONDS)
        controller.resetInterval()
        looper.idleFor(2, TimeUnit.SECONDS)
        assertEquals(0, pages)
        looper.idleFor(1, TimeUnit.SECONDS)
        assertEquals(1, pages)
        controller.stop()
    }

    @Test fun restartingReplacesThePreviousTimerRatherThanAddingAnother() {
        var pages = 0
        val controller = ImageAutoScrollController(Handler(Looper.getMainLooper()), { pages++; true })
        controller.start(1)
        controller.start(3)
        looper.idleFor(2, TimeUnit.SECONDS)
        assertEquals(0, pages)
        looper.idleFor(1, TimeUnit.SECONDS)
        assertEquals(1, pages)
        controller.stop()
    }

    @Test fun stoppingCancelsPendingWorkAndReleasesTheRunningState() {
        var pages = 0
        var changes = 0
        val controller = ImageAutoScrollController(
            Handler(Looper.getMainLooper()), { pages++; true }, { changes++ })
        controller.start(2)
        assertTrue(controller.isRunning)
        controller.stop()
        controller.stop()
        looper.idleFor(10, TimeUnit.SECONDS)
        assertFalse(controller.isRunning)
        assertEquals(0, pages)
        assertEquals(2, changes)
    }

    @Test fun anUnavailableNextImageStopsWithoutLooping() {
        var attempts = 0
        val controller = ImageAutoScrollController(Handler(Looper.getMainLooper()), { attempts++; false })
        controller.start(1)
        looper.idleFor(10, TimeUnit.SECONDS)
        assertFalse(controller.isRunning)
        assertEquals(1, attempts)
    }

    @Test fun pageSelectionDuringAnAutomaticAdvanceDoesNotDuplicateTheTimer() {
        var pages = 0
        lateinit var controller: ImageAutoScrollController
        controller = ImageAutoScrollController(Handler(Looper.getMainLooper()), {
            pages++
            controller.resetInterval()
            true
        })
        controller.start(1)
        looper.idleFor(3, TimeUnit.SECONDS)
        assertEquals(3, pages)
        controller.stop()
    }

    @Test fun secondsAreValidatedBeforeScheduling() {
        assertEquals(1, ImageAutoScrollController.parseIntervalSeconds("1"))
        assertEquals(3600, ImageAutoScrollController.parseIntervalSeconds(" 3600 "))
        for (input in listOf("", "0", "-1", "1.5", "abc", "3601", "9999999999999")) {
            assertNull(input, ImageAutoScrollController.parseIntervalSeconds(input))
        }
        val controller = ImageAutoScrollController(Handler(Looper.getMainLooper()), { true })
        for (seconds in listOf(0, -1, 3601, Int.MAX_VALUE)) {
            try { controller.start(seconds); fail("Invalid interval accepted") }
            catch (_: IllegalArgumentException) { }
        }
        assertFalse(controller.isRunning)
    }
}
