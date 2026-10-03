/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.app

import android.app.Application
import android.app.Dialog
import android.os.Bundle
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import java.net.URI
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.cryptomator.CryptomatorUnlockDialogFragment
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider
import me.zhanghai.android.files.theme.custom.CustomThemeHelper
import me.zhanghai.android.files.theme.night.NightModeHelper
import me.zhanghai.android.files.util.putArgs
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class AppActivityScreenSecurityTest {
    class Host : AppActivity()

    open class RecordingDialogFragment : DialogFragment() {
        var secureAtShow = false
        var hostSecureAtShow = false

        override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
            object : Dialog(requireContext()) {
                override fun show() {
                    secureAtShow = window!!.attributes.flags and FLAG_SECURE != 0
                    hostSecureAtShow = requireActivity().window.attributes.flags and FLAG_SECURE != 0
                    super.show()
                }
            }
    }

    class SensitiveDialogFragment : RecordingDialogFragment() {
        override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
            super.onCreateDialog(savedInstanceState).apply {
                window!!.addFlags(FLAG_SECURE)
            }
    }

    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        val application = RuntimeEnvironment.getApplication()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, application)
        CustomThemeHelper.initialize(application)
        NightModeHelper.initialize(application)
    }

    @Test
    fun ordinaryScreenAndDialogRemainCapturable() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val dialog = RecordingDialogFragment()
            dialog.showNow(controller.get().supportFragmentManager, "ordinary")
            assertFalse(dialog.secureAtShow)
            assertFalse(dialog.hostSecureAtShow)
        }
    }

    @Test
    fun dialogsInProtectedScreenAreSecureBeforeTheyAppear() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            host.window.addFlags(FLAG_SECURE)
            val dialog = RecordingDialogFragment()
            dialog.showNow(host.supportFragmentManager, "vault-file-confirmation")
            assertTrue(dialog.secureAtShow)
            assertTrue(dialog.hostSecureAtShow)
        }
    }

    @Test
    fun sensitiveDialogProtectsBackgroundAndExistingDialogsBeforeItAppears() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val existing = RecordingDialogFragment()
            existing.showNow(host.supportFragmentManager, "existing")
            assertFalse(existing.secureAtShow)

            val sensitive = SensitiveDialogFragment()
            sensitive.showNow(host.supportFragmentManager, "password-or-preview")
            assertTrue(sensitive.secureAtShow)
            assertTrue(sensitive.hostSecureAtShow)
            assertTrue(existing.requireDialog().window!!.attributes.flags and FLAG_SECURE != 0)

            sensitive.dismissNow()
            val confirmation = RecordingDialogFragment()
            confirmation.showNow(host.supportFragmentManager, "inactive-vault-pane-confirmation")
            assertTrue(confirmation.secureAtShow)
        }
    }

    @Test
    fun nestedDialogsInProtectedScreenAreSecureBeforeTheyAppear() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            host.window.addFlags(FLAG_SECURE)
            val parent = Fragment()
            host.supportFragmentManager.beginTransaction().add(parent, "pane").commitNow()
            val dialog = RecordingDialogFragment()
            dialog.showNow(parent.childFragmentManager, "vault-file-confirmation")
            assertTrue(dialog.secureAtShow)
        }
    }

    @Test
    fun passwordDialogProtectsBackgroundBeforeAnySessionIsUnlocked() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            assertFalse(host.window.attributes.flags and FLAG_SECURE != 0)
            val root = LinuxFileSystemProvider.getPath(
                URI("file:///storage/emulated/0/Documents/vault")
            )
            val dialog = CryptomatorUnlockDialogFragment()
                .putArgs(CryptomatorUnlockDialogFragment.Args(root))
            dialog.showNow(host.supportFragmentManager, "unlock")
            assertTrue(dialog.requireDialog().window!!.attributes.flags and FLAG_SECURE != 0)
            assertTrue(host.window.attributes.flags and FLAG_SECURE != 0)
        }
    }

    @Test
    fun restoredSensitiveDialogProtectsNewHostBeforeShowing() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            SensitiveDialogFragment().showNow(controller.get().supportFragmentManager, "sensitive")
            controller.recreate()
            val dialog = controller.get().supportFragmentManager.findFragmentByTag("sensitive")
                as SensitiveDialogFragment
            assertTrue(dialog.secureAtShow)
            assertTrue(dialog.hostSecureAtShow)
        }
    }
}
