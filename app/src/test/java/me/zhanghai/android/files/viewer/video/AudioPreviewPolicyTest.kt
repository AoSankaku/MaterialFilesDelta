/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.video

import me.zhanghai.android.files.file.asMimeType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioPreviewPolicyTest {
    @Test
    fun ordinaryAudioUsesTheInAppPreviewButChooserStaysExternal() {
        val audio = "audio/mpeg".asMimeType()

        assertTrue(shouldOpenAudioPreview(audio, withChooser = false, secureVaultPath = false))
        assertFalse(shouldOpenAudioPreview(audio, withChooser = true, secureVaultPath = false))
    }

    @Test
    fun secureVaultAudioUsesTheProtectedInAppPreview() {
        assertTrue(shouldOpenAudioPreview(
            "audio/flac".asMimeType(), withChooser = true, secureVaultPath = true
        ))
        assertFalse(shouldOpenAudioPreview(
            "video/mp4".asMimeType(), withChooser = false, secureVaultPath = false
        ))
    }

    @Test
    fun audioControlsStayVisibleWhileVideoControlsMayAutoHide() {
        assertFalse(shouldAutoHidePlaybackControls(isAudioMode = true, active = true, isPlaying = true))
        assertTrue(shouldAutoHidePlaybackControls(isAudioMode = false, active = true, isPlaying = true))
        assertFalse(shouldAutoHidePlaybackControls(isAudioMode = false, active = false, isPlaying = true))
    }
}
