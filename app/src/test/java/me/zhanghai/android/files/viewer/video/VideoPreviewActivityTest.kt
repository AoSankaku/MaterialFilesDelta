/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.video

import java8.nio.file.Paths
import me.zhanghai.android.files.file.asMimeType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoPreviewActivityTest {
    @Test
    fun supportsAudioAndVideoFilesButRejectsOtherMimeTypesAndDirectories() {
        val audioPath = Paths.get("/music/recording.mp3")

        assertTrue(VideoPreviewActivity.isSupported(audioPath, "audio/mpeg".asMimeType()))
        assertTrue(VideoPreviewActivity.isSupported(audioPath, "video/mp4".asMimeType()))
        assertFalse(VideoPreviewActivity.isSupported(audioPath, "application/pdf".asMimeType()))
        assertFalse(VideoPreviewActivity.isSupported(Paths.get("/"), "audio/mpeg".asMimeType()))
    }
}
