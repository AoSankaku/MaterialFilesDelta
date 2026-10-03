package me.zhanghai.android.files.viewer.video

import android.app.Application
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.textfield.TextInputEditText
import me.zhanghai.android.files.R
import me.zhanghai.android.files.file.asMimeType
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class VideoDetailsDialogTest {
    class Host : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_MaterialFiles_Immersive)
            super.onCreate(savedInstanceState)
        }
    }

    @Test
    fun vaultDetailsShowMetadataWithSecureWindowAndUnsavedFields() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val dialog = createVideoDetailsDialog(
                host, "private-video.mp4", "video/mp4".asMimeType(), null,
                VideoPlaybackInfo(65_000, 1920, 1080, 1024), secure = true
            )
            try {
                dialog.show()
                assertTrue(dialog.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                val fields = textFields(dialog.window!!.decorView)
                val values = fields.map { it.text.toString() }
                assertTrue(values.contains("private-video.mp4"))
                assertTrue(values.contains("video/mp4"))
                assertTrue(values.contains("01:05"))
                assertFalse(values.contains(host.getString(R.string.unknown)))
                assertTrue(values.contains(host.getString(
                    R.string.file_properties_media_dimensions_format, 1920, 1080
                )))
                assertTrue(fields.all { !it.isSaveEnabled })
            } finally {
                dialog.dismiss()
            }
        }
    }

    @Test
    fun metadataUnavailableBeforePlaybackDoesNotCrashOrInventValues() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val dialog = createVideoDetailsDialog(
                host, "video.mkv", "video/x-matroska".asMimeType(), null, null, secure = false
            )
            try {
                dialog.show()
                val values = textFields(dialog.window!!.decorView).map { it.text.toString() }
                assertEquals(3, values.count { it == host.getString(R.string.unknown) })
            } finally {
                dialog.dismiss()
            }
        }
    }

    private fun textFields(view: View): List<TextInputEditText> = when (view) {
        is TextInputEditText -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { textFields(view.getChildAt(it)) }
        else -> emptyList()
    }
}
