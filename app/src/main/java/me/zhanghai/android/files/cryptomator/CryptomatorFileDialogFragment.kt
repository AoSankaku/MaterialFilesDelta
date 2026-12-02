/*
 * Copyright (c) 2026 Cryptomator vault integration contributors.
 */
package me.zhanghai.android.files.cryptomator

import android.app.Dialog
import android.os.Bundle
import android.text.InputType
import android.text.method.ScrollingMovementMethod
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Button
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.zhanghai.android.files.R
import me.zhanghai.android.files.filelist.name
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.guessFromPath
import me.zhanghai.android.files.file.isEditableTextFileName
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
    private var saveButton: Button? = null
    private var preview: DocumentPreview? = null
    private var fileEtag: String? = null
    private var loadJob: Job? = null
    private var saveJob: Job? = null
    private val lockListener = Runnable {
        if (!args.path.isLockedCryptomatorPath) return@Runnable
        loadJob?.cancel()
        saveJob?.cancel()
        editor?.text?.clear()
        fileEtag = null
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
                val text = MimeType.guessFromPath(args.path.name)
                    .isEditableTextFileName(args.path.name)
                if (!image && !pdf && !text) {
                    throw java.io.IOException("Unsupported preview")
                }
                withContext(Dispatchers.IO) {
                    val resource = when {
                        image || pdf -> CryptomatorFileSystemProvider.openMountedReader(args.path)
                        solid -> SolidText.read(args.path)
                        else -> CryptomatorFileSystemProvider.readVaultFile(args.path)
                    }
                    // Publish ownership before withContext can discard its result on cancellation.
                    opened = resource
                }
                if (!isAdded || dialog?.isShowing != true || args.path.isLockedCryptomatorPath) {
                    return@launch
                }
                container.removeAllViews()
                if (pdf || image) {
                    val views = SecureViews(requireActivity())
                    val failure = Runnable { dismissAllowingStateLoss() }
                    preview = DocumentPreview(requireActivity(), views,
                        opened as RemoteStore.Reader, args.path.name, failure)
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
                    fileEtag = file.etag
                    val decoded = try {
                        if (file.bytes.size > MAX_EDITABLE_TEXT_BYTES) {
                            throw IOException("Text exceeds size limit")
                        }
                        StandardCharsets.UTF_8.newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(file.bytes))
                    } finally {
                        try {
                            file.close()
                        } finally {
                            opened = null
                        }
                    }
                    val views = SecureViews(requireActivity())
                    val editorHeight = (resources.displayMetrics.heightPixels * MAX_EDITOR_HEIGHT_RATIO)
                        .toInt()
                    val readOnly = args.path.fileSystem.isReadOnly
                    try {
                        editor = views.input("", false).apply {
                            inputType = inputType or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                            isSingleLine = false
                            minLines = 8
                            maxHeight = editorHeight
                            isVerticalScrollBarEnabled = true
                            if (readOnly) {
                                // Keep read-only files scrollable without enabling editing or the IME.
                                isFocusable = false
                                isFocusableInTouchMode = false
                                isCursorVisible = false
                                keyListener = null
                                movementMethod = ScrollingMovementMethod.getInstance()
                                isLongClickable = false
                            }
                            setText(decoded)
                        }
                    } finally {
                        if (decoded.hasArray()) decoded.array().fill('\u0000')
                    }
                    container.addView(
                        editor,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                    )
                    if (!readOnly) {
                        saveButton = views.button(getString(R.string.save)) { saveText() }
                        container.addView(saveButton)
                    }
                }
                opened = null // Preview readers transfer ownership to their viewer; text is wiped.
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (_: Exception) {
                if (isAdded && !args.path.isLockedCryptomatorPath) {
                    editor?.text?.clear()
                    editor = null
                    saveButton = null
                    fileEtag = null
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
        if (saveJob?.isActive == true || args.path.isLockedCryptomatorPath ||
            args.path.fileSystem.isReadOnly) return
        val editable = editor?.text ?: return
        val etag = fileEtag ?: return
        if (editable.length > MAX_EDITABLE_TEXT_BYTES) {
            editor?.error = getString(R.string.cryptomator_text_too_large)
            return
        }
        val chars = CharArray(editable.length)
        for (index in chars.indices) chars[index] = editable[index]
        val buffer = try {
            StandardCharsets.UTF_8.encode(CharBuffer.wrap(chars))
        } finally {
            chars.fill('\u0000')
        }
        if (buffer.remaining() > MAX_EDITABLE_TEXT_BYTES) {
            if (buffer.hasArray()) buffer.array().fill(0)
            editor?.error = getString(R.string.cryptomator_text_too_large)
            return
        }
        val bytes = ByteArray(buffer.remaining())
        try {
            buffer.get(bytes)
        } finally {
            if (buffer.hasArray()) buffer.array().fill(0)
        }
        editor?.isEnabled = false
        saveButton?.isEnabled = false
        saveJob = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            var saved = false
            try {
                withContext(Dispatchers.IO) {
                    CryptomatorFileSystemProvider.overwriteVaultFile(args.path, bytes, etag)
                }
                saved = true
                dismissAllowingStateLoss()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (isAdded) editor?.error = getString(R.string.cryptomator_operation_failed)
            } finally {
                bytes.fill(0)
                saveJob = null
                if (!saved && isAdded && !args.path.isLockedCryptomatorPath) {
                    editor?.isEnabled = true
                    saveButton?.isEnabled = true
                }
            }
        }.also { job ->
            // A lifecycle cancellation may happen before a lazy coroutine begins executing.
            job.invokeOnCompletion { bytes.fill(0) }
            job.start()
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
        fileEtag = null
        saveButton = null
        super.onDestroy()
    }

    @Parcelize
    class Args(val path: @WriteWith<ParcelableParceler> Path) : ParcelableArgs

    companion object {
        private const val MAX_EDITABLE_TEXT_BYTES = 1024 * 1024
        private const val MAX_EDITOR_HEIGHT_RATIO = 0.55f

        fun show(fragment: androidx.fragment.app.Fragment, path: Path) {
            if (fragment.parentFragmentManager.isStateSaved) return
            CryptomatorFileDialogFragment().putArgs(Args(path))
                .show(fragment.parentFragmentManager, "cryptomator.file")
        }
    }
}
