/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.video

import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.isAudio

/** Keep ordinary audio opens in-app while preserving the explicit external chooser action. */
internal fun shouldOpenAudioPreview(mimeType: MimeType, withChooser: Boolean, secureVaultPath: Boolean): Boolean =
    mimeType.isAudio && (!withChooser || secureVaultPath)

/** Audio controls stay visible while playing; video controls may hide after inactivity. */
internal fun shouldAutoHidePlaybackControls(isAudioMode: Boolean, active: Boolean, isPlaying: Boolean): Boolean =
    !isAudioMode && active && isPlaying
