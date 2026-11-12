/* Copyright (c) 2026 Material Files contributors. */
package me.zhanghai.android.files.fileaction

import android.app.Application
import android.os.Looper
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.fragment.app.commitNow
import java.io.File
import java.util.UUID
import java8.nio.file.Paths
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.filelist.ArchiveNameEncodingRecoveryView
import me.zhanghai.android.files.filelist.ArchiveStatusView
import me.zhanghai.android.files.provider.archive.ArchiveNameEncodingRequiredException
import me.zhanghai.android.files.provider.archive.archiver.ArchiveNameEncodingSuggestion
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Native Skia rendering inside the JVM; no emulator, browser or visible window is created. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ArchiveEncodingRenderTest {
    @Test fun longJapaneseNamesAndLargeLandscapeTextRemainScrollableWithReachableActions() {
        for ((width, height, scale, night) in listOf(
            RenderSize(360, 640, 1f, false),
            RenderSize(640, 360, 1.3f, true)
        )) {
            RuntimeEnvironment.setQualifiers(
                "ja-w${width}dp-h${height}dp-${if (width > height) "land" else "port"}-${if (night) "night" else "notnight"}-mdpi"
            )
            val application = RuntimeEnvironment.getApplication()
            val configuration = Configuration(application.resources.configuration).apply { fontScale = scale }
            application.resources.updateConfiguration(configuration, application.resources.displayMetrics)
            TestFileSystemProvider.install()
            Class.forName("me.zhanghai.android.files.app.AppProviderKt")
                .getDeclaredField("application").apply { isAccessible = true }.set(null, application)
            Robolectric.buildActivity(ArchiveNameEncodingPromptTest.Host::class.java).setup().use { controller ->
                val host = controller.get()
                val parent = Fragment()
                host.supportFragmentManager.commitNow { add(parent, "parent") }
                val root = Paths.get("/tmp/長い日本語の資料-${UUID.randomUUID()}.zip").createArchiveRootPath()
                val original = "�T���l/".repeat(5) + "�T���l.jpg"
                val repaired = "日本語フォルダー/".repeat(5) + "表紙①フ\u3099ァイル.jpg"
                val fragment = ArchiveNameEncodingDialogFragment.showInline(parent,
                    ArchiveNameEncodingRequiredException(root,
                        ArchiveNameEncodingSuggestion("windows-31j", original, repaired))) {}!!
                parent.childFragmentManager.executePendingTransactions()
                shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
                val dialog = fragment.requireDialog() as AlertDialog
                dialog.window!!.setLayout(width - 32, ViewGroup.LayoutParams.WRAP_CONTENT)
                shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
                val decor = dialog.window!!.decorView
                assertEquals(repaired, dialog.findViewById<TextView>(R.id.archiveNameEncodingRepairedName)!!.text.toString())
                for (button in listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEUTRAL, AlertDialog.BUTTON_NEGATIVE)) {
                    val action = dialog.getButton(button)
                    assertTrue(action.height >= 48)
                    val visible = Rect()
                    assertTrue("Action $button is not globally visible; bounds=${rect(action)}", action.getGlobalVisibleRect(visible))
                    assertEquals("A dialog action must not be clipped: $button ${rect(action)} visible=$visible", action.height, visible.height())
                }
                capture(decor, "confirmation-${width}x${height}", night)
                dialog.cancel()
                parent.childFragmentManager.executePendingTransactions()

                val recovery = ArchiveNameEncodingRecoveryView(host).apply { show({}, {}) }
                host.setContentView(recovery)
                shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
                measure(recovery, width, height)
                assertTrue(recovery.findViewById<View>(R.id.archiveEncodingRetry).height >= 48)
                capture(recovery, "recovery-${width}x${height}", night)
                val status = ArchiveStatusView(host).apply { bind(true, "windows-31j") {} }
                host.setContentView(status)
                shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
                measure(status, width, height)
                assertTrue(status.findViewById<View>(R.id.archiveEncodingChange).height >= 48)
                capture(status, "status-${width}x${height}", night)
            }
        }
    }

    private fun rect(view: View): Rect = Rect(view.left, view.top, view.right, view.bottom)

    private fun measure(view: View, width: Int, maxHeight: Int) {
        view.layoutParams = (view.layoutParams ?: ViewGroup.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT))
            .apply { this.width = width; this.height = ViewGroup.LayoutParams.WRAP_CONTENT }
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST))
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
    }

    private fun capture(view: View, name: String, night: Boolean) {
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(if (night) Color.rgb(18, 18, 18) else Color.WHITE)
        view.draw(canvas)
        val directory = File("build/archive-encoding-ui").apply { mkdirs() }
        File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private data class RenderSize(val width: Int, val height: Int, val scale: Float, val night: Boolean)
}
