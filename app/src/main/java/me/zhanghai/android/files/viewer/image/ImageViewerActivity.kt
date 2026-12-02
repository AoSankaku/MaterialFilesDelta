/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.image

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.fragment.app.commit
import java8.nio.file.Path
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.app.StartupRecovery
import me.zhanghai.android.files.BuildConfig
import me.zhanghai.android.files.cryptomator.isCryptomatorContentPath
import me.zhanghai.android.files.cryptomator.isCryptomatorPath
import me.zhanghai.android.files.cryptomator.isLockedCryptomatorPath
import me.zhanghai.android.files.util.extraPathList
import me.zhanghai.android.files.util.putArgs
import java.net.URI

class ImageViewerActivity : AppActivity() {
    private var containsVaultPaths = false

    override fun onCreate(savedInstanceState: Bundle?) {
        if (StartupRecovery.shouldRecover) {
            super.onCreate(null)
            return
        }
        containsVaultPaths = intent.hasCryptomatorPathHint
        super.onCreate(if (containsVaultPaths) null else savedInstanceState)
        if (isRecoveryRedirected) return

        if (containsVaultPaths) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            findViewById<View>(android.R.id.content).isSaveFromParentEnabled = false
        }
        val paths = try {
            intent.extraPathList
        } catch (e: RuntimeException) {
            e.printStackTrace()
            finish()
            return
        }
        if (paths.any { it.isCryptomatorPath }) {
            containsVaultPaths = true
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            findViewById<View>(android.R.id.content).isSaveFromParentEnabled = false
        }
        if (paths.isEmpty() || paths.any { !it.isImageViewerFile }) {
            finish()
            return
        }

        // Calls ensureSubDecor().
        findViewById<View>(android.R.id.content)
        if (savedInstanceState == null || containsVaultPaths) {
            if (supportFragmentManager.findFragmentById(android.R.id.content) != null) return
            val intent = intent
            val position = positionFrom(intent)
            val fragment = ImageViewerFragment()
                .putArgs(ImageViewerFragment.Args(intent, position))
            supportFragmentManager.commit { add(android.R.id.content, fragment) }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (containsVaultPaths) outState.clear()
    }

    companion object {
        /** Previewing a sync conflict must not offer deletion of the source being compared. */
        const val EXTRA_READ_ONLY_PREVIEW = "me.zhanghai.android.files.extra.READ_ONLY_IMAGE_PREVIEW"
        private val EXTRA_POSITION = "${ImageViewerActivity::class.java.name}.extra.POSITION"
        private val EXTRA_MIME_TYPES = "${ImageViewerActivity::class.java.name}.extra.MIME_TYPES"

        @JvmOverloads
        fun putExtras(
            intent: Intent,
            paths: List<Path>,
            position: Int,
            mimeTypes: List<String>? = null
        ) {
            // All extra put here must be framework classes, or we may crash the resolver activity.
            intent.extraPathList = paths
            intent.putExtra(EXTRA_POSITION, position)
            if (mimeTypes == null) {
                intent.removeExtra(EXTRA_MIME_TYPES)
            } else {
                intent.putStringArrayListExtra(EXTRA_MIME_TYPES, ArrayList(mimeTypes))
            }
        }

        internal fun positionFrom(intent: Intent): Int = intent.getIntExtra(EXTRA_POSITION, 0)

        @Suppress("DEPRECATION")
        internal fun mimeTypesFrom(intent: Intent): List<String>? =
            intent.getStringArrayListExtra(EXTRA_MIME_TYPES)
    }

    private val Intent.hasCryptomatorPathHint: Boolean
        get() {
            if (hasExtra("${BuildConfig.APPLICATION_ID}.extra.PRIVATE_VAULT_PATH")
                || data?.scheme == "cryptomator") return true
            val pathUris = try {
                @Suppress("DEPRECATION")
                getSerializableExtra("${BuildConfig.APPLICATION_ID}.extra.PATH_URI_LIST") as? List<URI>
            } catch (_: RuntimeException) {
                null
            }
            if (pathUris?.any { it.scheme == "cryptomator" || it.toString().contains("cryptomator:") } == true) return true
            val pathUri = getStringExtra("${BuildConfig.APPLICATION_ID}.extra.PATH_URI") ?: return false
            return pathUri.contains("cryptomator:") || try {
                URI(pathUri).scheme == "cryptomator"
            } catch (_: Exception) {
                false
            }
        }
}

internal val Path.isImageViewerFile: Boolean
    get() = fileName != null && !isLockedCryptomatorPath &&
        (!isCryptomatorContentPath || isCryptomatorPath)
