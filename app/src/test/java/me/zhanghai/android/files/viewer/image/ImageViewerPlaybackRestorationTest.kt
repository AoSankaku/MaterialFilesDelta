package me.zhanghai.android.files.viewer.image

import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.widget.FrameLayout
import androidx.viewpager2.widget.ViewPager2
import java8.nio.file.Paths
import java8.nio.file.spi.FileSystemProvider
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.cryptomator.CryptomatorFileSystemProvider
import me.zhanghai.android.files.cryptomator.CryptomatorSessions
import me.zhanghai.android.files.file.asMimeType
import me.zhanghai.android.files.theme.custom.CustomThemeHelper
import me.zhanghai.android.files.theme.night.NightModeHelper
import me.zhanghai.android.files.viewer.video.VideoBrightnessSession
import me.zhanghai.android.files.viewer.video.VideoPlaybackSnapshot
import me.zhanghai.android.files.viewer.video.VideoPlaybackView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Answers
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.spy
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28], qualifiers = "night")
@LooperMode(LooperMode.Mode.PAUSED)
class ImageViewerPlaybackRestorationTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        if (FileSystemProvider.installedProviders().none { it.scheme == "cryptomator" }) {
            FileSystemProvider.installProvider(CryptomatorFileSystemProvider)
        }
        val application = RuntimeEnvironment.getApplication()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }.set(null, application)
        CustomThemeHelper.initialize(application)
        NightModeHelper.initialize(application)
    }

    @Test
    fun rotationPreservesPlayingVideoPositionAndSpeed() = checkRotation(
        VideoPlaybackSnapshot(42_000, 1.5f, true)
    )

    @Test
    fun rotationPreservesPausedVideoPositionAndSpeed() = checkRotation(
        VideoPlaybackSnapshot(73_000, 0.75f, false)
    )

    @Test
    fun repeatedRotationPreservesThePendingResumePosition() = checkRotation(
        VideoPlaybackSnapshot(42_000, 1.5f, true), rotations = 2
    )

    @Test
    fun vaultRotationPreservesPlaybackWithoutSavingSensitiveInstanceState() = checkRotation(
        VideoPlaybackSnapshot(42_000, 1.5f, false), vault = true, brightness = 0.65f
    )

    @Test
    fun repeatedRotationRetainsTheVideoBrightnessAdjustment() = checkRotation(
        VideoPlaybackSnapshot(42_000, 1.5f, false), rotations = 2, brightness = 0.35f
    )

    private fun checkRotation(
        snapshot: VideoPlaybackSnapshot,
        rotations: Int = 1,
        vault: Boolean = false,
        brightness: Float? = null
    ) {
        val root = if (vault) {
            val entry = mock(CryptomatorSessions.Entry::class.java) { invocation ->
                if (invocation.method.name == "isUsable") true
                else Answers.RETURNS_DEFAULTS.answer(invocation)
            }
            CryptomatorFileSystemProvider.mount(Paths.get("/vault"), entry)
        } else Paths.get("/movies")
        try {
            val paths = listOf(root.resolve("first.mp4"), root.resolve("second.mp4"))
            val intent = Intent(RuntimeEnvironment.getApplication(), ImageViewerActivity::class.java)
                .apply { ImageViewerActivity.putExtras(this, paths, 0) }
            Robolectric.buildActivity(ImageViewerActivity::class.java, intent)
                .create().start().resume().use { controller ->
                    val activity = controller.get()
                    val pager = activity.findViewById<ViewPager2>(R.id.viewPager)
                    pager.setCurrentItem(1, false)
                    val adapter = pager.adapter as ImageViewerAdapter
                    // Keep native decoder IO outside these activity/adapter lifecycle tests.
                    adapter.setForeground(false)
                    val player = bindVideo(activity, adapter, 1)
                    player.open(paths[1], "video/mp4".asMimeType(), snapshot)
                    assertEquals(snapshot, player.getPlaybackSnapshot())
                    if (brightness != null) {
                        val session = brightnessSession(player)
                        session.activate(player, activity.window)
                        session.setBrightness(player, brightness)
                        assertEquals(brightness, activity.window.attributes.screenBrightness, 0f)
                    }

                    repeat(rotations) {
                        if (vault) {
                            val state = Bundle()
                            controller.saveInstanceState(state)
                            assertTrue("Vault viewer must keep instance state empty", state.isEmpty)
                        }
                        controller.recreate()
                        val recreated = controller.get()
                        val restoredPager = recreated.findViewById<ViewPager2>(R.id.viewPager)
                        assertEquals("Rotation must keep the selected video", 1, restoredPager.currentItem)
                        val restoredAdapter = restoredPager.adapter as ImageViewerAdapter
                        restoredAdapter.setForeground(false)
                        val restoredPlayer = bindVideo(recreated, restoredAdapter, 1)
                        assertEquals("Rotation must keep playback state", snapshot,
                            restoredPlayer.getPlaybackSnapshot())
                        if (brightness != null) {
                            brightnessSession(restoredPlayer).activate(restoredPlayer, recreated.window)
                            assertEquals("Rotation must keep the adjusted brightness", brightness,
                                recreated.window.attributes.screenBrightness, 0f)
                        }
                    }
                }
        } finally {
            if (vault) root.fileSystem.close()
        }
    }

    private fun brightnessSession(player: VideoPlaybackView): VideoBrightnessSession =
        VideoPlaybackView::class.java.getDeclaredField("brightnessSession")
            .apply { isAccessible = true }.get(player) as VideoBrightnessSession

    private fun bindVideo(
        activity: ImageViewerActivity,
        adapter: ImageViewerAdapter,
        position: Int
    ): VideoPlaybackView {
        val holder = spy(adapter.onCreateViewHolder(FrameLayout(activity), 0))
        doReturn(position).`when`(holder).bindingAdapterPosition
        adapter.onBindViewHolder(holder, position)
        shadowOf(Looper.getMainLooper()).idle()
        return holder.videoPlayer!!
    }
}
