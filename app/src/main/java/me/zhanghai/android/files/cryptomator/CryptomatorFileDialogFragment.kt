/*
 * Copyright (c) 2026 Cryptomator vault integration contributors.
 */
package me.zhanghai.android.files.cryptomator

import android.app.Dialog
import android.os.Bundle
import android.view.WindowManager
import android.widget.LinearLayout
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.zhanghai.android.files.R
import me.zhanghai.android.files.filelist.name
import me.zhanghai.android.files.util.ParcelableArgs
import me.zhanghai.android.files.util.ParcelableParceler
import me.zhanghai.android.files.util.args
import me.zhanghai.android.files.util.putArgs
import org.deltavault.core.RemoteStore
import java.io.IOException
import java.util.Locale

/** Isolated document preview for formats that fall back to a dialog. */
class CryptomatorFileDialogFragment : DialogFragment() {
    private val args by args<Args>()
    private lateinit var container: LinearLayout
    private var preview: DocumentPreview? = null
    private var loadJob: Job? = null
    private val lockListener = Runnable {
        if (!args.path.isLockedCryptomatorPath) return@Runnable
        loadJob?.cancel()
        preview?.close()
        container.removeAllViews()
        dismissAllowingStateLoss()
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val views = SecureViews(requireActivity())
        container = views.column()
        container.addView(views.text(getString(R.string.loading), 16, views.MUTED))
        return MaterialAlertDialogBuilder(requireContext())
            .setTitle(args.path.name)
            .setView(container)
            .setNegativeButton(R.string.close, null)
            .create().apply {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
    }

    override fun onStart() {
        super.onStart()
        CryptomatorSessions.forApplication(requireActivity().application).addLockListener(lockListener)
        if (args.path.isLockedCryptomatorPath) {
            dismissAllowingStateLoss()
            return
        }
        preview?.setForeground(true)
        if (preview != null || loadJob?.isActive == true) return
        loadJob = lifecycleScope.launch {
            var opened: RemoteStore.Reader? = null
            try {
                val extension = args.path.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (extension !in setOf("jpg", "jpeg", "png", "webp", "avif", "gif", "pdf")) {
                    throw IOException("Unsupported preview")
                }
                withContext(Dispatchers.IO) {
                    // Publish ownership before withContext can discard its result on cancellation.
                    opened = CryptomatorFileSystemProvider.openMountedReader(args.path)
                }
                if (!isAdded || dialog?.isShowing != true || args.path.isLockedCryptomatorPath) {
                    return@launch
                }
                container.removeAllViews()
                val views = SecureViews(requireActivity())
                val document = DocumentPreview(
                    requireActivity(), views, checkNotNull(opened), args.path.name,
                    Runnable { dismissAllowingStateLoss() }
                )
                opened = null // The preview now owns the reader.
                preview = document
                container.addView(document.view)
                dialog?.window?.setLayout(-1, -1)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (isAdded && !args.path.isLockedCryptomatorPath) {
                    container.removeAllViews()
                    container.addView(SecureViews(requireActivity()).text(
                        getString(R.string.cryptomator_preview_failed), 16, SecureViews(requireActivity()).MUTED))
                }
            } finally {
                opened?.close()
            }
        }
    }

    override fun onStop() {
        preview?.setForeground(false)
        super.onStop()
    }

    override fun onDestroy() {
        CryptomatorSessions.forApplication(requireActivity().application).removeLockListener(lockListener)
        preview?.close()
        preview = null
        super.onDestroy()
    }

    @Parcelize
    class Args(val path: @WriteWith<ParcelableParceler> Path) : ParcelableArgs

    companion object {
        fun show(fragment: androidx.fragment.app.Fragment, path: Path) {
            if (fragment.parentFragmentManager.isStateSaved) return
            CryptomatorFileDialogFragment().putArgs(Args(path))
                .show(fragment.parentFragmentManager, "cryptomator.file")
        }
    }
}
