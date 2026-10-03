package me.zhanghai.android.files.viewer.image

import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import java.io.Serializable
import java.net.URI
import java.util.UUID
import me.zhanghai.android.files.BuildConfig
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.theme.custom.CustomThemeHelper
import me.zhanghai.android.files.theme.night.NightModeHelper
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28], qualifiers = "night")
class ImageViewerSecurityTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        val application = RuntimeEnvironment.getApplication()
        val field = Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
        field.set(null, application)
        CustomThemeHelper.initialize(application)
        NightModeHelper.initialize(application)
    }

    private fun expiredVaultIntent(): Intent = Intent().putExtra(
        "${BuildConfig.APPLICATION_ID}.extra.PATH_URI_LIST",
        arrayListOf(URI("cryptomator://${UUID.randomUUID()}/expired-token")) as Serializable
    )

    @Test
    fun expiredVaultMountClosesViewerInsteadOfRestoringStaleFragments() {
        val savedState = Bundle().apply {
            putBundle("androidx.lifecycle.BundlableSavedStateRegistry.key", Bundle().apply {
                putBundle("android:support:fragments", Bundle().apply {
                    putString("state", "stale vault fragment")
                })
            })
        }
        Robolectric.buildActivity(ImageViewerActivity::class.java, expiredVaultIntent())
            .create(savedState).use { controller ->
                assertTrue(controller.get().isFinishing)
                assertTrue(controller.get().window.attributes.flags and FLAG_SECURE != 0)
            }
    }

    @Test
    fun vaultViewerDoesNotSaveFragmentOrViewState() {
        Robolectric.buildActivity(ImageViewerActivity::class.java, expiredVaultIntent())
            .create().use { controller ->
                val state = Bundle()
                controller.saveInstanceState(state)
                assertTrue("vault viewer leaked saved instance state", state.isEmpty)
            }
    }
}
