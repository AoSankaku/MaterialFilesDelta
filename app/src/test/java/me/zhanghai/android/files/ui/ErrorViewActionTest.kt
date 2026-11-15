/* Copyright (c) 2026 Material Files contributors. */
package me.zhanghai.android.files.ui

import android.app.Application
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ErrorViewActionTest {
    class Host : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_MaterialFiles)
            super.onCreate(savedInstanceState)
        }
    }
    @Before fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }
    @Test fun anErrorCanOfferAnActionAndClearingItRemovesTheCallback() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val view = ErrorView(controller.get())
            view.showError(IllegalStateException("decode failed"), ErrorContext.IMAGE)
            var opened = 0
            view.setAction("Open with", { opened++ })
            val button = view.findViewById<View>(R.id.error_action)
            assertEquals(View.VISIBLE, button.visibility)
            button.performClick()
            assertEquals(1, opened)
            view.clear()
            assertEquals(View.GONE, button.visibility)
            button.performClick()
            assertEquals(1, opened)
        }
    }
    @Test fun aNewErrorDoesNotInheritThePreviousFilesAction() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val view = ErrorView(controller.get())
            view.showError(null, ErrorContext.VIDEO)
            var oldFileOpened = false
            view.setAction("Open with", { oldFileOpened = true })
            view.showError(IllegalStateException("another file failed"), ErrorContext.IMAGE)
            val button = view.findViewById<View>(R.id.error_action)
            assertEquals(View.GONE, button.visibility)
            button.performClick()
            assertFalse(oldFileOpened)
        }
    }
}
