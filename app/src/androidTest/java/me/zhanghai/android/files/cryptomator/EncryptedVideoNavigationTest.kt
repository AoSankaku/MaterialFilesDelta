package me.zhanghai.android.files.cryptomator

import android.content.Intent
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java8.nio.file.Paths
import me.zhanghai.android.files.R
import me.zhanghai.android.files.solidexplorer.SolidExplorerFolder
import me.zhanghai.android.files.solidexplorer.SolidExplorerWriteSettings
import me.zhanghai.android.files.viewer.image.ImageViewerActivity
import me.zhanghai.android.files.viewer.video.VideoPlaybackView
import org.deltavault.core.LocalStore
import org.deltavault.core.RemoteStore
import org.deltavault.core.VaultCreator

class EncryptedVideoNavigationTest : InstrumentationTestCase() {
    fun testNextAndPreviousVideoKeepLocalVaultsUnlocked() {
        val context = instrumentation.targetContext
        val external = checkNotNull(context.getExternalFilesDir(null))
        val fixture = File(external, "vault-video-test-${UUID.randomUUID()}").canonicalFile
        assertTrue(fixture.mkdir())
        val video = instrumentation.context.assets.open("outside-preview.mp4").use { it.readBytes() }
        val password = "video-navigation-fixture-password".toCharArray()
        val owner = CryptomatorSessions.forApplication(context.applicationContext as android.app.Application)
        val names = List(5) { "video-$it.mp4" }
        try {
            for (solid in listOf(false, true)) {
                val file = File(fixture, if (solid) "videos.sec" else "vault")
                assertTrue(file.mkdir())
                val physical = Paths.get(file.path)
                val entry = if (solid) {
                    val permission = SolidExplorerWriteSettings(File(fixture, "test-write-permission"))
                    permission.setAllowed(true)
                    val folder = SolidExplorerFolder.create(LocalDocumentTree(file.path), password, permission)
                    try {
                        val source = object : RemoteStore.Reader {
                            override fun size() = video.size.toLong()
                            override fun readFully(position: Long, destination: ByteArray, offset: Int, length: Int) {
                                video.copyInto(destination, offset, position.toInt(), position.toInt() + length)
                            }
                            override fun close() = Unit
                        }
                        for (name in names) folder.writeNew(null, name, source)
                        checkNotNull(onMain { owner.createSolid(physical, folder, AutoLockSettings.DEFAULT_SECONDS) })
                    } catch (error: Throwable) {
                        folder.close()
                        throw error
                    }
                } else {
                    val store = LocalStore(LocalDocumentTree(file.path))
                    val session = VaultCreator.create(store, password)
                    try {
                        for (name in names) session.writeNew("", name, video)
                        checkNotNull(onMain { owner.create(physical, session, store, AutoLockSettings.DEFAULT_SECONDS, null) })
                    } catch (error: Throwable) {
                        session.close()
                        throw error
                    }
                }
                var activity: ImageViewerActivity? = null
                try {
                    val mounted = CryptomatorFileSystemProvider.mount(physical, entry)
                    val intent = Intent(context, ImageViewerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ImageViewerActivity.putExtras(intent, names.map(mounted::resolve), 0, List(names.size) { "video/mp4" })
                    val viewer = instrumentation.startActivitySync(intent) as ImageViewerActivity
                    activity = viewer
                    val positions = names.indices.toList() + (names.lastIndex - 1 downTo 0).toList()
                    for ((step, position) in positions.withIndex()) {
                        val player = awaitPlayer(viewer, entry, position)
                        val target = positions.getOrNull(step + 1) ?: break
                        val action = if (target > position) R.string.video_controls_next_video
                            else R.string.video_controls_previous_video
                        onMain {
                            val button = control(player, viewer.getString(action))
                            assertEquals(View.VISIBLE, button.visibility)
                            assertTrue(button.performClick())
                        }
                    }
                    assertTrue(entry.isUsable)
                } finally {
                    onMain {
                        activity?.finish()
                        owner.revoke(entry, false)
                    }
                    instrumentation.waitForIdleSync()
                }
            }
        } finally {
            password.fill('\u0000')
            video.fill(0)
            assertTrue(fixture.deleteRecursively())
        }
    }

    private fun awaitPlayer(activity: ImageViewerActivity, entry: CryptomatorSessions.Entry, position: Int): VideoPlaybackView {
        val prepared = VideoPlaybackView::class.java.getDeclaredField("hasPrepared").apply { isAccessible = true }
        val deadline = SystemClock.elapsedRealtime() + 12_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val player = onMain {
                assertTrue("Vault locked while switching videos (${entry.lockReason})", entry.isUsable)
                val pager = activity.findViewById<ViewPager2>(R.id.viewPager)
                if (pager?.currentItem != position) return@onMain null
                val recycler = pager.getChildAt(0) as RecyclerView
                val page = recycler.findViewHolderForAdapterPosition(position)?.itemView ?: return@onMain null
                (findView(page) { it is VideoPlaybackView } as? VideoPlaybackView)?.takeIf { prepared.getBoolean(it) }
            }
            if (player != null) return player
            SystemClock.sleep(30)
        }
        error("Video at position $position did not prepare")
    }

    private fun control(player: VideoPlaybackView, description: String): View =
        checkNotNull(findView(player) { it.contentDescription == description })

    private fun findView(root: View, matches: (View) -> Boolean): View? {
        if (matches(root)) return root
        if (root is ViewGroup) for (index in 0 until root.childCount) {
            findView(root.getChildAt(index), matches)?.let { return it }
        }
        return null
    }

    private fun <T> onMain(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(block)) }
        return result.get().getOrThrow()
    }
}
