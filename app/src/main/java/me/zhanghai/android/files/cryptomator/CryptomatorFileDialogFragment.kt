/*
 * Copyright (c) 2026 Cryptomator vault integration contributors.
 */
package me.zhanghai.android.files.cryptomator

import android.app.Dialog
import android.os.Bundle
import android.text.InputType
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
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
import org.deltavault.core.VaultSession
import org.deltavault.core.RemoteStore
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale

/** Keeps text editing and isolated document parsing inside the app and outside saved state. */
class CryptomatorFileDialogFragment : DialogFragment() {
    private val args by args<Args>()
    private lateinit var container: LinearLayout
    private var editor: EditText? = null
    private var preview: DocumentPreview? = null
    private var textFile: VaultSession.ReadFile? = null
    private var loadJob: Job? = null
    private val lockListener = Runnable {
        if (!args.path.isLockedCryptomatorPath) return@Runnable
        loadJob?.cancel()
        editor?.text?.clear()
        textFile?.close()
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
        if (preview != null || editor != null || loadJob?.isActive == true) return
        loadJob = lifecycleScope.launch {
            var opened: AutoCloseable? = null
            try {
                val extension = args.path.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                val solid = args.path.isSolidExplorerPath
                val image = extension in setOf("jpg", "jpeg", "png", "webp", "avif", "gif")
                val pdf = extension == "pdf"
                val text = extension in setOf("txt", "md", "csv", "tsv", "json", "xml", "log", "ini", "yaml", "yml", "html", "css", "js")
                if (!image && !pdf && !text) {
                    throw java.io.IOException("Unsupported preview")
                }
                withContext(Dispatchers.IO) {
                    opened = when {
                        solid && (image || pdf) -> CryptomatorFileSystemProvider.openMountedReader(args.path)
                        solid -> SolidText.read(args.path)
                        pdf -> CryptomatorFileSystemProvider.openVaultStream(args.path)
                        else -> CryptomatorFileSystemProvider.readVaultFile(args.path)
                    }
                }
                if (!isResumed || args.path.isLockedCryptomatorPath) return@launch
                container.removeAllViews()
                if (pdf || image) {
                    val views = SecureViews(requireActivity())
                    val failure = Runnable { dismissAllowingStateLoss() }
                    preview = if (solid) DocumentPreview(requireActivity(), views,
                        opened as RemoteStore.Reader, args.path.name, failure)
                    else if (pdf) DocumentPreview(requireActivity(), views,
                        opened as org.deltavault.core.VaultStream, args.path.name, failure)
                    else DocumentPreview(requireActivity(), views,
                        opened as VaultSession.ReadFile, args.path.name, failure)
                    container.addView(preview!!.view)
                    dialog?.window?.setLayout(-1, -1)
                } else if (solid) {
                    val views = SecureViews(requireActivity())
                    (opened as SolidText).use { content ->
                        container.addView(ScrollView(requireContext()).apply {
                            addView(views.text(content.text.toString(), 16, views.INK))
                        })
                    }
                } else {
                    val file = opened as VaultSession.ReadFile
                    if (file.bytes.size > 1024 * 1024) throw java.io.IOException("Text exceeds size limit")
                    val decoded = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(java.nio.ByteBuffer.wrap(file.bytes))
                    val views = SecureViews(requireActivity())
                    editor = views.input("", false).apply {
                        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                        isSingleLine = false
                        minLines = 8
                        setText(decoded)
                    }
                    if (decoded.hasArray()) decoded.array().fill('\u0000')
                    container.addView(editor)
                    if (args.path.fileSystem.isReadOnly) editor?.isEnabled = false
                    else container.addView(views.button(getString(R.string.save)) { saveText() })
                    textFile = file
                }
                opened = null // The viewer/textFile now owns and wipes these resources.
            } catch (error: kotlinx.coroutines.CancellationException) {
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

    private class SolidText(val text: CharBuffer) : AutoCloseable {
        override fun close() {
            if (text.hasArray()) text.array().fill('\u0000')
        }

        companion object {
            fun read(path: Path): SolidText = CryptomatorFileSystemProvider.openMountedReader(path).use { reader ->
                val size = reader.size()
                if (size < 0 || size > 1024 * 1024) throw IOException("Text exceeds preview size limit")
                val bytes = ByteArray(size.toInt())
                try {
                    var offset = 0
                    while (offset < bytes.size) {
                        val count = minOf(bytes.size - offset, RemoteStore.MAX_RANGE_BYTES)
                        reader.readFully(offset.toLong(), bytes, offset, count)
                        offset += count
                    }
                    SolidText(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).apply {
                        if (hasRemaining() && get(0) == '\uFEFF') position(1)
                    })
                } finally {
                    bytes.fill(0)
                }
            }
        }
    }

    private fun saveText() {
        val editable = editor?.text ?: return
        val etag = textFile?.etag ?: return
        val chars = CharArray(editable.length)
        for (index in chars.indices) chars[index] = editable[index]
        val buffer = StandardCharsets.UTF_8.encode(CharBuffer.wrap(chars))
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        chars.fill('\u0000')
        if (buffer.hasArray()) buffer.array().fill(0)
        editor?.isEnabled = false
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    CryptomatorFileSystemProvider.overwriteVaultFile(args.path, bytes, etag)
                }
                dismiss()
            } catch (_: Exception) {
                if (isAdded) editor?.error = getString(R.string.cryptomator_operation_failed)
                editor?.isEnabled = true
            } finally {
                bytes.fill(0)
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
        editor?.text?.clear()
        textFile?.close()
        textFile = null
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
