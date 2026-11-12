/* Copyright (c) 2026 Material Files contributors. */
package me.zhanghai.android.files.viewer.image

import android.app.Application
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.commitNow
import java.io.File
import java.util.concurrent.TimeUnit
import me.zhanghai.android.files.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Native host rendering only: no browser/emulator/desktop window is opened. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageAutoScrollRenderTest {
    @Test fun intervalAndActionsRemainVisibleWithLargerTextInBothOrientations() {
        for ((locale, width, height, orientation) in listOf(
            RenderSize("ja", 320, 480, "port"), RenderSize("en", 640, 360, "land")
        )) {
            RuntimeEnvironment.setQualifiers("$locale-w${width}dp-h${height}dp-$orientation-notnight-mdpi")
            val application = RuntimeEnvironment.getApplication()
            val configuration = Configuration(application.resources.configuration).apply { fontScale = 1.3f }
            application.resources.updateConfiguration(configuration, application.resources.displayMetrics)
            Robolectric.buildActivity(ImageAutoScrollDialogTest.Host::class.java).setup().use { controller ->
                val parent = ImageAutoScrollDialogTest.Parent()
                controller.get().supportFragmentManager.commitNow { add(parent, "parent") }
                ImageAutoScrollDialogFragment.show(parent, 5)
                parent.childFragmentManager.executePendingTransactions()
                shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
                val fragment = parent.childFragmentManager.fragments.single() as ImageAutoScrollDialogFragment
                val dialog = fragment.requireDialog() as AlertDialog
                dialog.window!!.setLayout(width - 32, ViewGroup.LayoutParams.WRAP_CONTENT)
                shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
                for (view in listOf(dialog.findViewById<View>(R.id.imageAutoScrollSecondsEdit)!!,
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE), dialog.getButton(AlertDialog.BUTTON_NEGATIVE))) {
                    val visible = Rect()
                    assertTrue(view.getGlobalVisibleRect(visible))
                    // TextInputEditText expands its visible rect to the whole input layout.
                    // Compare its real screen bounds rather than assuming equal local heights.
                    val location = IntArray(2).also { view.getLocationOnScreen(it) }
                    val bounds = Rect(location[0], location[1], location[0] + view.width,
                        location[1] + view.height)
                    assertTrue("An input/action is clipped: $bounds visible=$visible", visible.contains(bounds))
                    assertTrue(view.height >= 48)
                }
                val decor = dialog.window!!.decorView
                val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
                decor.draw(Canvas(bitmap))
                val directory = File("build/image-auto-scroll-ui").apply { mkdirs() }
                File(directory, "dialog-$locale-${width}x${height}.png").outputStream().use {
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
                bitmap.recycle()
            }
        }
    }
    private data class RenderSize(val locale: String, val width: Int, val height: Int, val orientation: String)
}
