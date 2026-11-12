/* Copyright (c) 2026 Material Files contributors. */
package me.zhanghai.android.files.filelist

import android.app.Application
import android.view.ContextThemeWrapper
import android.view.View
import android.widget.TextView
import me.zhanghai.android.files.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ArchiveEncodingViewsTest {
    private val context get() = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_MaterialFiles)

    @Test fun cancelledConfirmationHasRecoveryActionsRatherThanAnError() {
        var retried = 0
        var kept = 0
        val view = ArchiveNameEncodingRecoveryView(context)
        view.show(onRetry = { retried++ }, onKeep = { kept++ })
        assertEquals(View.VISIBLE, view.visibility)
        assertEquals(context.getString(R.string.archive_name_encoding_cancelled_title),
            view.findViewById<TextView>(R.id.archiveEncodingRecoveryTitle).text.toString())
        view.findViewById<View>(R.id.archiveEncodingRetry).performClick()
        view.show(onRetry = { retried++ }, onKeep = { kept++ })
        view.findViewById<View>(R.id.archiveEncodingKeep).performClick()
        assertEquals(1, retried)
        assertEquals(1, kept)
        view.clear()
        assertEquals(View.GONE, view.visibility)
    }

    @Test fun statusCanShowBothIncompleteDownloadAndEncodingWithoutAPercentage() {
        val view = ArchiveStatusView(context)
        var opened = 0
        view.bind(downloading = true, charsetName = "windows-31j", onChange = { opened++ })
        assertEquals(View.VISIBLE, view.visibility)
        assertEquals(View.VISIBLE, view.findViewById<View>(R.id.archiveDownloadStatus).visibility)
        assertEquals(View.VISIBLE, view.findViewById<View>(R.id.archiveEncodingStatus).visibility)
        assertFalse(view.findViewById<TextView>(R.id.archiveDownloadStatus).text.contains("%"))
        view.findViewById<View>(R.id.archiveEncodingChange).performClick()
        assertEquals(1, opened)
        view.bind(downloading = false, charsetName = null, onChange = {})
        assertEquals(View.GONE, view.visibility)
    }

    @Test fun completionKeepsTheStatusHeaderHeightToPreserveTheReadingPosition() {
        val view = ArchiveStatusView(context)
        fun measure() {
            view.measure(View.MeasureSpec.makeMeasureSpec(280, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.AT_MOST))
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        }
        view.bind(true, "windows-31j") {}
        measure()
        val previousHeight = view.height
        view.bind(false, "windows-31j", completed = true) {}
        measure()
        assertEquals(previousHeight, view.height)
        assertEquals(context.getString(R.string.archive_encoding_download_complete_status),
            view.findViewById<TextView>(R.id.archiveDownloadStatus).text.toString())
    }
}
