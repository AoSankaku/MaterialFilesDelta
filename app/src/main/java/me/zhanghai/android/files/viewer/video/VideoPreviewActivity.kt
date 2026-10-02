/*
 * Copyright (c) 2026 Material Files contributors.
 */
package me.zhanghai.android.files.viewer.video

import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.os.Bundle
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.MediaController
import android.widget.VideoView
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.cryptomator.CryptomatorVault
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.file.isVideo
import me.zhanghai.android.files.file.guessFromPath
import me.zhanghai.android.files.util.extraPath
import java8.nio.file.Path

/** Plays an ordinary filesystem video in-app so an unlocked vault remains foreground-owned. */
class VideoPreviewActivity : AppActivity() {
    private var videoView: VideoView? = null
    private var sourceUri: android.net.Uri? = null
    private var savedPosition = 0
    private var resumePlayback = true
    private var prepared = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val path = intent.extraPath
        val mimeType = intent.getStringExtra(EXTRA_MIME_TYPE)?.let(::parseMimeType)
            ?: path?.let { MimeType.guessFromPath(it.toString()) }
        if (path == null || mimeType == null || !isSupported(path, mimeType)
            || CryptomatorVault.findContainingVault(path) != null) {
            finish()
            return
        }

        sourceUri = path.fileProviderUri
        setContentView(FrameLayout(this))
        preparePlayback()
    }

    override fun onStart() {
        super.onStart()
        if (videoView == null && sourceUri != null) preparePlayback()
    }

    override fun onStop() {
        val view = videoView
        if (view != null && prepared) {
            savedPosition = view.currentPosition.coerceAtLeast(0)
            resumePlayback = view.isPlaying
        }
        releasePlayback()
        super.onStop()
    }

    override fun onDestroy() {
        releasePlayback()
        sourceUri = null
        super.onDestroy()
    }

    private fun preparePlayback() {
        val uri = sourceUri ?: return
        val video = VideoView(this)
        val controller = MediaController(this)
        controller.setAnchorView(video)
        video.setMediaController(controller)
        video.setOnPreparedListener { player: MediaPlayer ->
            if (videoView !== video) return@setOnPreparedListener
            prepared = true
            player.setScreenOnWhilePlaying(true)
            if (savedPosition > 0) video.seekTo(savedPosition)
            if (resumePlayback) {
                video.start()
                controller.show()
            }
        }
        video.setOnCompletionListener {
            resumePlayback = false
            savedPosition = video.currentPosition.coerceAtLeast(0)
        }
        video.setOnErrorListener { _, _, _ ->
            finish()
            true
        }
        videoView = video
        setContentView(
            FrameLayout(this).apply {
                addView(video, ViewGroup.LayoutParams(-1, -1))
            }
        )
        video.setVideoURI(uri)
    }

    private fun releasePlayback() {
        val view = videoView ?: return
        videoView = null
        prepared = false
        try {
            view.stopPlayback()
            view.setMediaController(null)
            view.setOnPreparedListener(null)
            view.setOnCompletionListener(null)
            view.setOnErrorListener(null)
        } catch (_: RuntimeException) {
            // The MediaPlayer may already have been released by the platform.
        }
    }

    companion object {
        private const val EXTRA_MIME_TYPE = "me.zhanghai.android.files.extra.VIDEO_MIME_TYPE"

        @JvmStatic
        fun isSupported(path: Path, mimeType: MimeType = MimeType.guessFromPath(path.toString())): Boolean =
            path.fileName != null && mimeType.isVideo

        @JvmStatic
        fun createIntent(context: Context, path: Path, mimeType: MimeType): Intent =
            Intent(context, VideoPreviewActivity::class.java)
                .setAction(Intent.ACTION_VIEW)
                .setDataAndType(path.fileProviderUri, mimeType.value)
                .putExtra(EXTRA_MIME_TYPE, mimeType.value)
                .apply { extraPath = path }
    }

    private fun parseMimeType(value: String): MimeType? =
        try { MimeType(value) } catch (_: IllegalArgumentException) { null }
}