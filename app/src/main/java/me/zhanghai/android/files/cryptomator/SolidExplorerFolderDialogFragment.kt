package me.zhanghai.android.files.cryptomator

import android.app.Dialog
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.ScrollView
import androidx.activity.OnBackPressedCallback
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.nio.ByteBuffer
import java8.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.zhanghai.android.files.R
import me.zhanghai.android.files.filelist.name
import me.zhanghai.android.files.provider.document.documentTreeUri
import me.zhanghai.android.files.provider.document.documentUri
import me.zhanghai.android.files.provider.document.isDocumentPath
import me.zhanghai.android.files.provider.linux.isLinuxPath
import me.zhanghai.android.files.solidexplorer.SolidExplorerFolder
import me.zhanghai.android.files.solidexplorer.SolidExplorerFolder.Entry
import me.zhanghai.android.files.util.ParcelableArgs
import me.zhanghai.android.files.util.ParcelableParceler
import me.zhanghai.android.files.util.args
import me.zhanghai.android.files.util.putArgs
import org.deltavault.core.LocalStore
import org.deltavault.core.RemoteStore

/** Holds decrypted names and file contents only while the secure dialog is visible. */
@RequiresApi(26)
class SolidExplorerFolderDialogFragment : DialogFragment() {
    private val args by args<Args>()
    private lateinit var content: FrameLayout
    private lateinit var views: SecureViews
    private lateinit var input: TextInputLayout
    private lateinit var password: TextInputEditText
    private var session: SolidExplorerFolder? = null
    private var job: Job? = null
    private var unlockAttempt: UnlockAttempt? = null
    private var preview: DocumentPreview? = null
    private val pages = mutableListOf<Page>()
    private var showingFile = false
    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = goUp()
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        views = SecureViews(requireActivity())
        content = FrameLayout(requireContext()).apply { isSaveFromParentEnabled = false }
        val layout = views.column()
        layout.addView(views.text(args.root.name, 16, views.INK))
        input = TextInputLayout(layout.context).apply {
            hint = getString(R.string.solid_explorer_password)
            endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
        }
        password = TextInputEditText(input.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_DONE
            SecureViews.secure(this)
            setOnEditorActionListener { _, action, _ ->
                if (action != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
                unlock()
                true
            }
        }
        input.addView(password)
        layout.addView(input)
        content.addView(layout)
        return MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.solid_explorer_unlock_title)
            .setView(content)
            .setPositiveButton(R.string.cryptomator_unlock_action, null)
            .setNeutralButton(R.string.solid_explorer_open_raw, null)
            .setNegativeButton(R.string.close, null)
            .create().apply {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                if (Build.VERSION.SDK_INT >= 31) window?.setHideOverlayWindows(true)
                onBackPressedDispatcher.addCallback(back)
                setOnShowListener {
                    getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { unlock() }
                    getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                        if (session == null) {
                            parentFragmentManager.setFragmentResult(RAW_FOLDER_RESULT, Bundle().apply {
                                putParcelable(RAW_FOLDER_PATH, args.root as android.os.Parcelable)
                            })
                            dismiss()
                        } else {
                            goUp()
                        }
                    }
                }
            }
    }

    private fun unlock() {
        if (job?.isActive == true || session != null) return
        val editable = password.text ?: return
        if (editable.isEmpty()) {
            input.error = getString(R.string.solid_explorer_password_required)
            return
        }
        val chars = CharArray(editable.length) { editable[it] }
        editable.clear()
        input.error = null
        input.helperText = getString(R.string.solid_explorer_unlocking)
        password.isEnabled = false
        val alert = dialog as AlertDialog
        alert.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
        val resolver = requireContext().contentResolver
        val root = args.root
        val attempt = UnlockAttempt(chars)
        unlockAttempt = attempt
        job = lifecycleScope.launch {
            var candidate: SolidExplorerFolder? = null
            try {
                val entries = runInterruptible(Dispatchers.IO) {
                    val folder = try {
                        val tree = if (root.isDocumentPath) {
                            SafDocumentTree(resolver, root.documentTreeUri,
                                DocumentsContract.getDocumentId(root.documentUri), false, null)
                        } else {
                            check(root.isLinuxPath)
                            LocalDocumentTree(root.toAbsolutePath().normalize().toString(), false)
                        }
                        attempt.track(tree)
                        SolidExplorerFolder.unlock(tree, chars)
                    } finally {
                        chars.fill('\u0000')
                    }
                    candidate = folder
                    folder.list()
                }
                session = candidate
                candidate = null
                requireContext().getSystemService(InputMethodManager::class.java)
                    ?.hideSoftInputFromWindow(password.windowToken, 0)
                pages.add(Page(root.name, entries))
                alert.getButton(AlertDialog.BUTTON_POSITIVE).visibility = View.GONE
                alert.window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
                renderPage()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                input.error = getString(R.string.solid_explorer_unlock_error)
                input.helperText = null
                password.isEnabled = true
                alert.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
            } finally {
                candidate?.close()
                attempt.release()
                unlockAttempt = null
                chars.fill('\u0000')
            }
        }
    }

    private fun renderPage() {
        val page = pages.last()
        val alert = dialog as AlertDialog
        alert.setTitle(page.title)
        updateUpButton()
        content.removeAllViews()
        if (page.entries.isEmpty()) {
            content.addView(views.column().apply {
                addView(views.text(getString(R.string.solid_explorer_empty), 16, views.MUTED))
            })
            return
        }
        content.addView(ListView(content.context).apply {
            isSaveEnabled = false
            adapter = ArrayAdapter(context, android.R.layout.simple_list_item_1,
                page.entries.map { if (it.isDirectory) "${it.name}/" else it.name })
            setOnItemClickListener { _, _, position, _ -> openEntry(page.entries[position]) }
        })
    }

    private fun openEntry(entry: Entry) {
        val folder = session ?: return
        if (job?.isActive == true) return
        showingFile = !entry.isDirectory
        if (showingFile) (dialog as AlertDialog).setTitle(entry.name)
        updateUpButton()
        showStatus(R.string.loading)
        job = lifecycleScope.launch {
            var reader: RemoteStore.Reader? = null
            try {
                when {
                    entry.isDirectory -> {
                        val entries = runInterruptible(Dispatchers.IO) { folder.list(entry) }
                        pages.add(Page(entry.name, entries))
                        renderPage()
                    }
                    DocumentPreview.isImage(entry.name) || DocumentPreview.isPdf(entry.name) -> {
                        runInterruptible(Dispatchers.IO) { reader = folder.openReader(entry) }
                        preview = DocumentPreview(
                            requireActivity(), views, checkNotNull(reader), entry.name,
                            Runnable { showStatus(R.string.solid_explorer_preview_error) }
                        )
                        reader = null
                        content.removeAllViews()
                        content.addView(preview!!.view)
                    }
                    entry.name.substringAfterLast('.', "").lowercase() in TEXT_EXTENSIONS -> {
                        val text = runInterruptible(Dispatchers.IO) { decodeText(folder.readFile(entry, TEXT_LIMIT)) }
                        content.removeAllViews()
                        content.addView(ScrollView(content.context).apply {
                            addView(views.column().apply { addView(views.text(text, 16, views.INK)) })
                        })
                    }
                    else -> showStatus(R.string.solid_explorer_preview_unsupported)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (entry.isDirectory) {
                    renderPage()
                    android.widget.Toast.makeText(requireContext(), R.string.solid_explorer_list_error,
                        android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    showStatus(R.string.solid_explorer_preview_error)
                }
            } finally {
                reader?.close()
            }
        }
    }

    private fun showStatus(message: Int) {
        content.removeAllViews()
        content.addView(views.column().apply {
            addView(views.text(getString(message), 16, views.MUTED))
        })
    }

    private fun updateUpButton() {
        back.isEnabled = showingFile || pages.size > 1
        (dialog as AlertDialog).getButton(AlertDialog.BUTTON_NEUTRAL).apply {
            setText(R.string.file_list_action_navigate_up)
            visibility = if (back.isEnabled) View.VISIBLE else View.GONE
        }
    }

    private fun goUp() {
        job?.cancel()
        job = null
        preview?.close()
        preview = null
        if (showingFile) showingFile = false else if (pages.size > 1) pages.removeAt(pages.lastIndex)
        renderPage()
    }

    override fun onStop() {
        job?.cancel()
        unlockAttempt?.cancel()
        preview?.close()
        preview = null
        session?.close()
        session = null
        pages.clear()
        if (::password.isInitialized) password.text?.clear()
        if (::content.isInitialized) content.removeAllViews()
        dismissAllowingStateLoss()
        super.onStop()
    }

    private data class Page(val title: String, val entries: List<Entry>)

    // A provider may be waiting in a cancellable Binder request before unlock returns.
    private class UnlockAttempt(private val password: CharArray) {
        private var tree: LocalStore.DocumentTree? = null
        private var cancelled = false

        fun track(opened: LocalStore.DocumentTree) {
            synchronized(this) {
                if (!cancelled) {
                    tree = opened
                    return
                }
            }
            opened.close()
            throw CancellationException()
        }

        @Synchronized
        fun release() {
            tree = null
        }

        fun cancel() {
            val opened = synchronized(this) {
                cancelled = true
                password.fill('\u0000')
                tree.also { tree = null }
            }
            opened?.close()
        }
    }

    @Parcelize
    class Args(val root: @WriteWith<ParcelableParceler> Path) : ParcelableArgs

    companion object {
        const val RAW_FOLDER_RESULT = "solidExplorer.rawFolder"
        const val RAW_FOLDER_PATH = "path"
        private const val TAG = "solidExplorer.folder"
        private const val TEXT_LIMIT = 1024 * 1024
        private val TEXT_EXTENSIONS = setOf(
            "txt", "md", "csv", "tsv", "json", "xml", "log", "ini", "yaml", "yml", "html", "css", "js"
        )

        fun show(fragment: Fragment, root: Path) {
            val manager = fragment.childFragmentManager
            if (manager.isStateSaved || manager.findFragmentByTag(TAG) != null) return
            SolidExplorerFolderDialogFragment().putArgs(Args(root)).show(manager, TAG)
        }

        private fun decodeText(bytes: ByteArray): String {
            try {
                val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes))
                try {
                    if (text.hasRemaining() && text.get(0) == '\uFEFF') text.position(1)
                    return text.toString()
                } finally {
                    if (text.hasArray()) text.array().fill('\u0000')
                }
            } finally {
                bytes.fill(0)
            }
        }
    }
}
