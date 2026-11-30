/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.cryptomator

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.widget.Toolbar
import androidx.lifecycle.lifecycleScope
import java8.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.file.isPdf
import me.zhanghai.android.files.filelist.name
import me.zhanghai.android.files.provider.archive.isArchivePath
import me.zhanghai.android.files.provider.linux.isLinuxPath
import me.zhanghai.android.files.util.extraPath

class PdfViewerActivity : AppActivity() {
    private lateinit var content: FrameLayout
    private lateinit var status: TextView
    private var vaultPath: Path? = null
    private var sessions: CryptomatorSessions? = null
    private var preview: DocumentPreview? = null
    private var loadJob: Job? = null
    private var started = false
    private var initialPage = 0
    private val lockListener = Runnable {
        if (vaultPath?.isLockedCryptomatorPath != true) return@Runnable
        closePreview()
        vaultPath = null
        intent.extraPath = null
        supportActionBar?.title = ""
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isRecoveryRedirected) return

        val path = intent.extraPath
        if (path == null || path.isLockedCryptomatorPath || !supports(path)) {
            finish()
            return
        }
        if (path.isCryptomatorPath) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            vaultPath = path
            sessions = CryptomatorSessions.forApplication(application).also {
                it.addLockListener(lockListener)
            }
        }

        setContentView(R.layout.pdf_viewer_activity)
        content = findViewById(R.id.pdf_content)
        status = findViewById(R.id.pdf_status)
        setSupportActionBar(findViewById<Toolbar>(R.id.toolbar))
        supportActionBar?.apply {
            title = path.name
            setDisplayHomeAsUpEnabled(true)
        }
        initialPage = savedInstanceState?.getInt(STATE_PAGE) ?: 0
        load(path)
    }

    private fun load(path: Path) {
        loadJob = lifecycleScope.launch {
            var opened: PreviewSource? = null
            try {
                // Assign ownership before returning to Main so cancellation still closes the source.
                withContext(Dispatchers.IO) { opened = openSource(path) }
                val source = checkNotNull(opened)
                if (isFinishing || path.isLockedCryptomatorPath) return@launch
                val views = SecureViews(this@PdfViewerActivity)
                opened = null // DocumentPreview takes ownership even when construction fails.
                val document = DocumentPreview(
                    this@PdfViewerActivity, views, source, initialPage, ::showFailure
                )
                preview = document
                document.setForeground(started)
                content.removeAllViews()
                content.addView(document.view)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (!isFinishing && !path.isLockedCryptomatorPath) showFailure()
            } finally {
                opened?.close()
            }
        }
    }

    private fun openSource(path: Path): PreviewSource {
        if (path.isCryptomatorPath) {
            check(Build.VERSION.SDK_INT >= 26)
            val reader = CryptomatorFileSystemProvider.openMountedReader(path)
            return PreviewSource(this, reader, PreviewSource.MAX_PDF_BYTES, "PDF")
        }
        val descriptor = if (Build.VERSION.SDK_INT < 26) {
            // The provider's pre-26 compatibility descriptor may be a non-seekable pipe.
            ParcelFileDescriptor.open(path.toFile(), ParcelFileDescriptor.MODE_READ_ONLY)
        } else {
            checkNotNull(contentResolver.openFileDescriptor(path.fileProviderUri, "r"))
        }
        return PreviewSource(descriptor)
    }

    private fun showFailure() {
        preview = null
        content.removeAllViews()
        status.setText(R.string.vault_saf_open_file_failed)
        content.addView(status)
    }

    override fun onStart() {
        super.onStart()
        started = true
        preview?.setForeground(true)
    }

    override fun onStop() {
        started = false
        preview?.setForeground(false)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(STATE_PAGE, preview?.currentPage() ?: initialPage)
        super.onSaveInstanceState(outState)
    }

    private fun closePreview() {
        loadJob?.cancel()
        preview?.close()
        preview = null
    }

    override fun onDestroy() {
        sessions?.removeLockListener(lockListener)
        closePreview()
        super.onDestroy()
    }

    companion object {
        private const val STATE_PAGE = "page"

        fun canPreview(path: Path, mimeType: MimeType): Boolean =
            supports(path) &&
                (mimeType.isPdf || (path.isCryptomatorPath && DocumentPreview.isPdf(path.name)))

        private fun supports(path: Path): Boolean =
            !path.isArchivePath &&
                (Build.VERSION.SDK_INT >= 26 || (path.isLinuxPath && path.toFile().canRead()))

        fun createIntent(context: Context, path: Path): Intent =
            Intent(context, PdfViewerActivity::class.java).setType(MimeType.PDF.value)
                .apply { extraPath = path }
    }
}
