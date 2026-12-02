package me.zhanghai.android.files.viewer.image

import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import java.io.Serializable
import java.net.URI
import java.util.UUID
import java8.nio.file.Paths
import me.zhanghai.android.files.BuildConfig
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.cryptomator.CryptomatorFileSystemProvider
import me.zhanghai.android.files.cryptomator.CryptomatorSessions
import me.zhanghai.android.files.theme.custom.CustomThemeHelper
import me.zhanghai.android.files.theme.night.NightModeHelper
import me.zhanghai.android.files.util.extraPath
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Answers
import org.mockito.Mockito.mock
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
    fun expiredSingleVaultPathClosesViewerThroughViewRestoration() {
        // A missing Parcelable token restores the locked vault root, which has no file name.
        val path = CryptomatorFileSystemProvider.restorePath(
            Paths.get("/expired-vault"), UUID.randomUUID().toString(), null
        )
        assertNull(path.fileName)
        val intent = Intent(Intent.ACTION_VIEW).setType("image/jpeg").apply { extraPath = path }
        Robolectric.buildActivity(ImageViewerActivity::class.java, intent)
            .create().start().use { controller ->
                assertTrue(controller.get().isFinishing)
                assertTrue(controller.get().window.attributes.flags and FLAG_SECURE != 0)
            }
    }

    @Test
    fun vaultLockedBetweenActivityCreationAndFragmentStartClosesTheViewer() {
        val entry = mock(CryptomatorSessions.Entry::class.java) { invocation ->
            if (invocation.method.name == "isUsable") true
            else Answers.RETURNS_DEFAULTS.answer(invocation)
        }
        val file = CryptomatorFileSystemProvider.mount(Paths.get("/vault"), entry)
            .resolve("video.mp4")
        val intent = Intent(Intent.ACTION_VIEW).setType("video/mp4").apply { extraPath = file }
        try {
            Robolectric.buildActivity(ImageViewerActivity::class.java, intent)
                .create().use { controller ->
                    file.fileSystem.close()
                    // A path already held by the Activity can retain its name after revocation.
                    assertNotNull(file.fileName)
                    controller.start()
                    assertTrue(controller.get().isFinishing)
                }
        } finally {
            file.fileSystem.close()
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
