/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.video

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.cryptomator.CryptomatorSessions
import me.zhanghai.android.files.cryptomator.isCryptomatorContentPath
import me.zhanghai.android.files.cryptomator.isCryptomatorPath
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.file.isVideo
import me.zhanghai.android.files.file.guessFromPath
import me.zhanghai.android.files.provider.archive.isArchivePath
import me.zhanghai.android.files.util.extraPath
import java8.nio.file.Path

/** Plays a video in-app so an unlocked vault stays foreground-owned. */
class VideoPreviewActivity : AppActivity() {
    private var playerView: VideoPlaybackView? = null
    private var lockListenerRegistered = false
    private val lockListener = Runnable {
        playerView?.clearSource()
        playerView = null
        intent.extraPath = null
        if (!isFinishing) finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isRecoveryRedirected) return

        val path = intent.extraPath
        val mimeType = intent.getStringExtra(EXTRA_MIME_TYPE)?.let(::parseMimeType)
            ?: path?.let { MimeType.guessFromPath(it.toString()) }
        val directVaultPath = path?.isCryptomatorPath == true
        if (path?.isCryptomatorContentPath == true) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        if (path == null || mimeType == null || !isSupported(path, mimeType)
            || (path.isCryptomatorContentPath && !directVaultPath)
            || (path.isArchivePath && path.isCryptomatorContentPath)) {
            finish()
            return
        }

        if (directVaultPath) {
            CryptomatorSessions.forApplication(application).addLockListener(lockListener)
            lockListenerRegistered = true
        }
        playerView = VideoPlaybackView(this).also { view ->
            setContentView(view)
            view.open(path, mimeType)
        }
    }

    override fun onStart() {
        super.onStart()
        playerView?.setActive(true)
    }

    override fun onStop() {
        playerView?.setActive(false)
        super.onStop()
    }

    override fun onDestroy() {
        if (lockListenerRegistered) {
            CryptomatorSessions.forApplication(application).removeLockListener(lockListener)
            lockListenerRegistered = false
        }
        playerView?.clearSource()
        playerView = null
        super.onDestroy()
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
                .apply {
                    if (path.isCryptomatorContentPath) setType(mimeType.value)
                    else setDataAndType(path.fileProviderUri, mimeType.value)
                    putExtra(EXTRA_MIME_TYPE, mimeType.value)
                    extraPath = path
                }
    }

    private fun parseMimeType(value: String): MimeType? =
        try { MimeType(value) } catch (_: IllegalArgumentException) { null }
}
