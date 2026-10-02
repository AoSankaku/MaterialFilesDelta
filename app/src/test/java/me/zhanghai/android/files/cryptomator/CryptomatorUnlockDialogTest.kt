package me.zhanghai.android.files.cryptomator

import android.app.Application
import android.os.Bundle
import android.text.InputType
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.textfield.TextInputEditText
import java.net.URI
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider
import me.zhanghai.android.files.util.putArgs
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class CryptomatorUnlockDialogTest {
    class Host : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(com.google.android.material.R.style.Theme_MaterialComponents_DayNight_NoActionBar)
            super.onCreate(savedInstanceState)
        }
    }

    @Test fun passwordUsesSecureModalAndIsClearedWhenAppLeavesForeground() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val path = LinuxFileSystemProvider.getPath(
                URI.create("file:///storage/emulated/0/Documents/vault")
            )
            val fragment = CryptomatorUnlockDialogFragment()
                .putArgs(CryptomatorUnlockDialogFragment.Args(path))
            fragment.showNow(host.supportFragmentManager, "unlock")
            val dialog = fragment.requireDialog()
            assertTrue(dialog.isShowing)
            assertTrue(dialog.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            val field = CryptomatorUnlockDialogFragment::class.java.getDeclaredField("password")
            field.isAccessible = true
            val input = field.get(fragment) as TextInputEditText
            assertEquals(InputType.TYPE_TEXT_VARIATION_PASSWORD,
                input.inputType and InputType.TYPE_MASK_VARIATION)
            assertFalse(input.isSaveEnabled)
            assertFalse(input.isEnabled) // Folder permission is required before any unlock operation.
            input.setText("temporary-password")
            controller.pause().stop()
            assertEquals("", input.text.toString())
        }
    }
}
