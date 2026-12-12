package me.zhanghai.android.files.viewer.image

import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.widget.FrameLayout
import androidx.appcompat.view.menu.MenuBuilder
import androidx.lifecycle.ViewModelProvider
import androidx.viewpager2.widget.ViewPager2
import java8.nio.file.Path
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
import org.junit.Assert.assertFalse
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

    @Test
    fun deletionKeepsTheNextImageAcrossRotationAndFinishesWhenEmpty() {
        val paths = listOf("first.jpg", "middle.jpg", "last.jpg").map { Paths.get("/pictures/$it") }
        val intent = Intent(RuntimeEnvironment.getApplication(), ImageViewerActivity::class.java)
            .apply { ImageViewerActivity.putExtras(this, paths, 0) }
        Robolectric.buildActivity(ImageViewerActivity::class.java, intent)
            .create().start().resume().use { controller ->
                val activity = controller.get()
                val pager = activity.findViewById<ViewPager2>(R.id.viewPager)
                val adapter = pager.adapter as ImageViewerAdapter
                adapter.setForeground(false)
                pager.setCurrentItem(1, false)
                deletionModel(activity).completed.value = listOf(paths[1])
                assertEquals("last.jpg", activity.title.toString())
                assertEquals(listOf(paths[0], paths[2]), adapter.list)

                controller.recreate()
                val restored = controller.get()
                assertEquals("last.jpg", restored.title.toString())
                val model = deletionModel(restored)
                model.completed.value = listOf(paths[2])
                assertEquals("first.jpg", restored.title.toString())
                assertFalse(restored.isFinishing)
                model.completed.value = listOf(paths[0])
                assertTrue(restored.isFinishing)
            }
    }

    private fun deletionModel(activity: ImageViewerActivity): ImageDeletionViewModel {
        val fragment = activity.supportFragmentManager.fragments
            .filterIsInstance<ImageViewerFragment>().single()
        return ViewModelProvider(fragment)[ImageDeletionViewModel::class.java]
    }

    @Test
    fun delayedTrashKeepsTheViewedFileAndRestoresMimeTypesByPath() {
        val paths = listOf("first.jpg", "second.jpg", "clip").map { Paths.get("/pictures/$it") }
        val intent = Intent(RuntimeEnvironment.getApplication(), ImageViewerActivity::class.java)
            .apply {
                ImageViewerActivity.putExtras(
                    this, paths, 0, listOf("image/jpeg", "image/jpeg", "video/mp4")
                )
            }
        Robolectric.buildActivity(ImageViewerActivity::class.java, intent)
            .create().start().resume().use { controller ->
                val activity = controller.get()
                val pager = activity.findViewById<ViewPager2>(R.id.viewPager)
                (pager.adapter as ImageViewerAdapter).setForeground(false)
                pager.setCurrentItem(1, false)
                deletionModel(activity).completed.value = listOf(paths[0])
                assertEquals(0, pager.currentItem)
                assertEquals("second.jpg", activity.title.toString())

                controller.recreate()
                val restored = controller.get()
                val restoredPager = restored.findViewById<ViewPager2>(R.id.viewPager)
                (restoredPager.adapter as ImageViewerAdapter).setForeground(false)
                restoredPager.setCurrentItem(1, false)
                assertEquals("clip", restored.title.toString())
                val menu = MenuBuilder(restored)
                restored.menuInflater.inflate(R.menu.image_viewer, menu)
                restored.supportFragmentManager.fragments.filterIsInstance<ImageViewerFragment>()
                    .single().onPrepareOptionsMenu(menu)
                assertTrue(menu.findItem(R.id.action_video_details).isVisible)
                assertFalse(menu.findItem(R.id.action_delete).isVisible)
            }
    }

    @Test
    fun vaultImagesDoNotOfferUnsupportedDeletion() {
        val root = mountVault()
        try {
            val path = root.resolve("image.jpg")
            val intent = Intent(RuntimeEnvironment.getApplication(), ImageViewerActivity::class.java)
                .apply { ImageViewerActivity.putExtras(this, listOf(path), 0) }
            Robolectric.buildActivity(ImageViewerActivity::class.java, intent)
                .create().start().resume().use { controller ->
                    val activity = controller.get()
                    val fragment = activity.supportFragmentManager.fragments
                        .filterIsInstance<ImageViewerFragment>().single()
                    val menu = MenuBuilder(activity)
                    activity.menuInflater.inflate(R.menu.image_viewer, menu)
                    fragment.onPrepareOptionsMenu(menu)
                    assertFalse(menu.findItem(R.id.action_delete).isVisible)
                    fragment.delete(path, trash = false)
                    assertFalse(activity.isFinishing)
                }
        } finally {
            root.fileSystem.close()
        }
    }

    private fun mountVault(): Path {
        val entry = mock(CryptomatorSessions.Entry::class.java) { invocation ->
            if (invocation.method.name == "isUsable") true
            else Answers.RETURNS_DEFAULTS.answer(invocation)
        }
        return CryptomatorFileSystemProvider.mount(Paths.get("/vault"), entry)
    }

    private fun checkRotation(
        snapshot: VideoPlaybackSnapshot,
        rotations: Int = 1,
        vault: Boolean = false,
        brightness: Float? = null
    ) {
        val root = if (vault) mountVault() else Paths.get("/movies")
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
