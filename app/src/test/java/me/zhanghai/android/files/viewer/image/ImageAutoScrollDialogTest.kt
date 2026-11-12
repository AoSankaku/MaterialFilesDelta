/* Copyright (c) 2026 Material Files contributors. */
package me.zhanghai.android.files.viewer.image

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.view.KeyEvent
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import androidx.fragment.app.commitNow
import com.google.android.material.textfield.TextInputLayout
import me.zhanghai.android.files.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ImageAutoScrollDialogTest {
    class Host : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_MaterialFiles)
            super.onCreate(savedInstanceState)
        }
    }
    class Parent : Fragment(), ImageAutoScrollDialogFragment.Listener {
        var startedWith: Int? = null
        var starts = 0
        override fun startImageAutoScroll(intervalSeconds: Int) {
            startedWith = intervalSeconds
            starts++
        }
    }

    @Test fun choosingSecondsDoesNotStartUntilTheStartButtonIsPressed() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val parent = Parent()
            controller.get().supportFragmentManager.commitNow { add(parent, "parent") }
            ImageAutoScrollDialogFragment.show(parent, 7)
            parent.childFragmentManager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()
            val fragment = parent.childFragmentManager.fragments.single() as ImageAutoScrollDialogFragment
            val dialog = fragment.requireDialog() as AlertDialog
            val seconds = dialog.findViewById<EditText>(R.id.imageAutoScrollSecondsEdit)!!
            assertEquals("7", seconds.text.toString())
            assertNull(parent.startedWith)
            seconds.setText("12")
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            assertEquals(12, parent.startedWith)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(dialog.isShowing)
        }
    }

    @Test fun invalidSecondsKeepTheDialogOpenWithAnInlineError() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val parent = Parent()
            controller.get().supportFragmentManager.commitNow { add(parent, "parent") }
            ImageAutoScrollDialogFragment.show(parent, 5)
            parent.childFragmentManager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()
            val fragment = parent.childFragmentManager.fragments.single() as ImageAutoScrollDialogFragment
            val dialog = fragment.requireDialog() as AlertDialog
            dialog.findViewById<EditText>(R.id.imageAutoScrollSecondsEdit)!!.setText("0")
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            assertTrue(dialog.isShowing)
            assertNull(parent.startedWith)
            assertFalse(dialog.findViewById<TextInputLayout>(R.id.imageAutoScrollSecondsLayout)!!.error.isNullOrEmpty())
            dialog.findViewById<EditText>(R.id.imageAutoScrollSecondsEdit)!!.setText("3")
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            assertEquals(3, parent.startedWith)
        }
    }

    @Test fun cancellingNeverStartsTheTimerAndDuplicateRequestsDoNotStack() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val parent = Parent()
            controller.get().supportFragmentManager.commitNow { add(parent, "parent") }
            ImageAutoScrollDialogFragment.show(parent, 5)
            ImageAutoScrollDialogFragment.show(parent, 5)
            parent.childFragmentManager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, parent.childFragmentManager.fragments.size)
            val fragment = parent.childFragmentManager.fragments.single() as ImageAutoScrollDialogFragment
            (fragment.requireDialog() as AlertDialog).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            assertNull(parent.startedWith)
        }
    }

    @Test fun rotationKeepsTheUnsubmittedSecondsWithoutStarting() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val parent = Parent()
            controller.get().supportFragmentManager.commitNow { add(parent, "parent") }
            ImageAutoScrollDialogFragment.show(parent, 5)
            parent.childFragmentManager.executePendingTransactions()
            val fragment = parent.childFragmentManager.fragments.single() as ImageAutoScrollDialogFragment
            fragment.requireDialog().findViewById<EditText>(R.id.imageAutoScrollSecondsEdit).setText("23")
            controller.recreate()
            val restoredParent = controller.get().supportFragmentManager.findFragmentByTag("parent") as Parent
            val restoredDialog = restoredParent.childFragmentManager.fragments.single() as ImageAutoScrollDialogFragment
            assertEquals("23", restoredDialog.requireDialog().findViewById<EditText>(R.id.imageAutoScrollSecondsEdit).text.toString())
            assertNull(restoredParent.startedWith)
        }
    }

    @Test fun hardwareEnterStartsOnceWithTheChosenSeconds() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val parent = Parent()
            controller.get().supportFragmentManager.commitNow { add(parent, "parent") }
            ImageAutoScrollDialogFragment.show(parent, 5)
            val fragment = parent.childFragmentManager.fragments.single() as ImageAutoScrollDialogFragment
            val input = fragment.requireDialog().findViewById<EditText>(R.id.imageAutoScrollSecondsEdit)
            input.setText("11")
            input.requestFocus()
            input.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            input.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            assertEquals(11, parent.startedWith)
            assertEquals(1, parent.starts)
        }
    }
}
