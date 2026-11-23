package me.zhanghai.android.files.cryptomator

import android.app.Dialog
import android.content.ContentResolver
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.io.IOException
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
import me.zhanghai.android.files.util.ParcelableArgs
import me.zhanghai.android.files.util.ParcelableParceler
import me.zhanghai.android.files.util.args
import me.zhanghai.android.files.util.putArgs
import org.deltavault.core.LocalStore
import org.deltavault.core.RemoteStore
import org.deltavault.core.VaultSession

/** Holds decrypted names and file contents only while the secure dialog is visible. */
@RequiresApi(26)
class SolidExplorerFolderDialogFragment : DialogFragment() {
    private val args by args<Args>()
    private lateinit var content: FrameLayout
    private lateinit var views: SecureViews
    private lateinit var input: TextInputLayout
    private lateinit var password: TextInputEditText
    private lateinit var passwordLayout: LinearLayout
    private lateinit var passwordFolder: TextView
    private var lockedFolder: LockedFolder? = null
    private var cryptomatorOwner: CryptomatorSessions? = null
    private var job: Job? = null
    private var unlockAttempt: UnlockAttempt? = null
    private var preview: DocumentPreview? = null
    private val pages = mutableListOf<Page>()
    private var showingFile = false
    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = goUp()
    }
    private val onCryptomatorLocked = Runnable {
        if (args.root.isLockedCryptomatorPath) {
            clearBrowser()
            dismissAllowingStateLoss()
        }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        views = SecureViews(requireActivity())
        content = FrameLayout(requireContext()).apply { isSaveFromParentEnabled = false }
        passwordLayout = views.column()
        passwordFolder = views.text("", 16, views.INK)
        passwordLayout.addView(passwordFolder)
        input = TextInputLayout(passwordLayout.context).apply {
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
        passwordLayout.addView(input)
        showPassword(LockedFolder.Root(args.root))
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
                    getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                        if (lockedFolder is LockedFolder.Solid) goUp() else dismiss()
                    }
                    getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                        when (val target = lockedFolder) {
                            is LockedFolder.Root -> {
                                parentFragmentManager.setFragmentResult(RAW_FOLDER_RESULT, Bundle().apply {
                                    putParcelable(RAW_FOLDER_PATH, target.path as android.os.Parcelable)
                                })
                                dismiss()
                            }
                            is LockedFolder.Solid -> {
                                goUp()
                                openEntry(target.item, openRaw = true)
                            }
                            else -> goUp()
                        }
                    }
                    updateControls()
                }
            }
    }

    override fun onStart() {
        super.onStart()
        if (args.root.isCryptomatorPath) {
            cryptomatorOwner = CryptomatorSessions.forApplication(requireActivity().application).also {
                it.addLockListener(onCryptomatorLocked)
            }
            onCryptomatorLocked.run()
        }
    }

    private fun showPassword(target: LockedFolder) {
        lockedFolder = target
        passwordFolder.text = target.name
        password.transformationMethod = PasswordTransformationMethod.getInstance()
        password.text?.clear()
        input.error = null
        input.helperText = null
        input.hint = getString(
            if (target is LockedFolder.Cryptomator) R.string.cryptomator_password
            else R.string.solid_explorer_password
        )
        password.isEnabled = true
        content.removeAllViews()
        content.addView(passwordLayout)
        (dialog as? AlertDialog)?.setTitle(
            if (target is LockedFolder.Cryptomator) R.string.cryptomator_unlock
            else R.string.solid_explorer_unlock_title
        )
        updateControls()
    }

    private fun unlock() {
        val target = lockedFolder ?: return
        if (job?.isActive == true || args.root.isLockedCryptomatorPath) return
        val editable = password.text ?: return
        if (editable.isEmpty()) {
            input.error = getString(
                if (target is LockedFolder.Cryptomator) R.string.cryptomator_password_required
                else R.string.solid_explorer_password_required
            )
            return
        }
        val chars = CharArray(editable.length) { editable[it] }
        editable.clear()
        input.error = null
        input.helperText = getString(
            if (target is LockedFolder.Cryptomator) R.string.cryptomator_unlocking
            else R.string.solid_explorer_unlocking
        )
        password.isEnabled = false
        val alert = dialog as AlertDialog
        alert.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
        val resolver = requireContext().contentResolver
        val attempt = UnlockAttempt(chars)
        unlockAttempt = attempt
        job = lifecycleScope.launch {
            var candidate: AutoCloseable? = null
            try {
                val page = runInterruptible(Dispatchers.IO) {
                    if (target is LockedFolder.Cryptomator) {
                        val store = SolidExplorerVaultStore(target.item.folder, target.item.entry)
                        attempt.track(store)
                        val vault = try {
                            VaultSession.unlock(store, chars)
                        } catch (error: Throwable) {
                            store.close()
                            throw error
                        } finally {
                            chars.fill('\u0000')
                        }
                        candidate = vault
                        attempt.track(vault)
                        Page(target.name, cryptomatorItems(vault, ""), vault)
                    } else {
                        val folder = try {
                            val tree = when (target) {
                                is LockedFolder.Root -> openRootStorage(target.path, resolver)
                                is LockedFolder.Solid -> cryptomatorFolderStorage(
                                    target.item.vault, target.item.node
                                )
                                is LockedFolder.Cryptomator -> error("Unexpected vault type")
                            }
                            attempt.track(tree)
                            SolidExplorerFolder.unlock(tree, chars)
                        } finally {
                            chars.fill('\u0000')
                        }
                        candidate = folder
                        attempt.track(folder)
                        Page(target.name, folder.list().map { Item.Solid(folder, it) }, folder)
                    }
                }
                if (lockedFolder !== target || args.root.isLockedCryptomatorPath) return@launch
                pages.add(page)
                candidate = null
                lockedFolder = null
                requireContext().getSystemService(InputMethodManager::class.java)
                    ?.hideSoftInputFromWindow(password.windowToken, 0)
                passwordFolder.text = null
                alert.window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
                renderPage()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (lockedFolder !== target) return@launch
                input.error = getString(
                    if (target is LockedFolder.Cryptomator) R.string.cryptomator_unlock_failed
                    else R.string.solid_explorer_unlock_error
                )
                input.helperText = null
                password.isEnabled = true
                alert.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
            } finally {
                candidate?.close()
                attempt.release()
                if (unlockAttempt === attempt) unlockAttempt = null
                chars.fill('\u0000')
            }
        }
    }

    private fun openRootStorage(root: Path, resolver: ContentResolver): LocalStore.DocumentTree =
        when {
            root is CryptomatorPath -> cryptomatorFolderStorage(root)
            root.isDocumentPath -> SafDocumentTree(
                resolver, root.documentTreeUri, DocumentsContract.getDocumentId(root.documentUri),
                false, null
            )
            root.isLinuxPath -> LocalDocumentTree(root.toAbsolutePath().normalize().toString(), false)
            else -> throw IOException("Unsupported Solid Explorer storage")
        }

    private fun renderPage() {
        val page = pages.last()
        val alert = dialog as AlertDialog
        alert.setTitle(page.title)
        updateControls()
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

    private fun openEntry(entry: Item, openRaw: Boolean = false) {
        if (pages.isEmpty() || job?.isActive == true || args.root.isLockedCryptomatorPath) return
        showingFile = !entry.isDirectory
        if (showingFile) (dialog as AlertDialog).setTitle(entry.name)
        updateControls()
        showStatus(R.string.loading)
        job = lifecycleScope.launch {
            var reader: RemoteStore.Reader? = null
            try {
                when {
                    entry.isDirectory -> {
                        openDirectory(entry, openRaw)
                    }
                    DocumentPreview.isImage(entry.name) || DocumentPreview.isPdf(entry.name) -> {
                        runInterruptible(Dispatchers.IO) { reader = entry.openReader() }
                        preview = DocumentPreview(
                            requireActivity(), views, checkNotNull(reader), entry.name,
                            Runnable { showStatus(R.string.solid_explorer_preview_error) }
                        )
                        reader = null
                        content.removeAllViews()
                        content.addView(preview!!.view)
                    }
                    entry.name.substringAfterLast('.', "").lowercase() in TEXT_EXTENSIONS -> {
                        val text = runInterruptible(Dispatchers.IO) { decodeText(entry.readTextBytes()) }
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

    private suspend fun openDirectory(item: Item, openRaw: Boolean) {
        when (item) {
            is Item.Solid -> {
                val entries = runInterruptible(Dispatchers.IO) { item.folder.list(item.entry) }
                val fileNames = entries.filterNot { it.isDirectory }.map { it.name }.toSet()
                if (CryptomatorVault.hasVaultFiles(fileNames)) {
                    showPassword(LockedFolder.Cryptomator(item))
                    return
                }
                pages.add(Page(item.name, entries.map { Item.Solid(item.folder, it) }))
            }
            is Item.Cryptomator -> {
                if (!openRaw && item.name.endsWith(".sec", ignoreCase = true)) {
                    showPassword(LockedFolder.Solid(item))
                    return
                }
                val entries = runInterruptible(Dispatchers.IO) {
                    cryptomatorItems(item.vault, item.node.directoryId)
                }
                pages.add(Page(item.name, entries))
            }
        }
        renderPage()
    }

    private fun showStatus(message: Int) {
        content.removeAllViews()
        content.addView(views.column().apply {
            addView(views.text(getString(message), 16, views.MUTED))
        })
    }

    private fun updateControls() {
        val alert = dialog as? AlertDialog ?: return
        val target = lockedFolder
        val isRootPrompt = target is LockedFolder.Root
        val isNestedSolidPrompt = target is LockedFolder.Solid
        val canOpenRaw = isRootPrompt || isNestedSolidPrompt
        back.isEnabled = showingFile || pages.size > 1 || (target != null && !isRootPrompt)
        alert.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            visibility = if (target != null) View.VISIBLE else View.GONE
            isEnabled = password.isEnabled
        }
        alert.getButton(AlertDialog.BUTTON_NEUTRAL)?.apply {
            setText(if (canOpenRaw) R.string.solid_explorer_open_raw else R.string.file_list_action_navigate_up)
            visibility = if (canOpenRaw || back.isEnabled) View.VISIBLE else View.GONE
        }
        alert.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply {
            setText(if (isNestedSolidPrompt) R.string.file_list_action_navigate_up else R.string.close)
        }
    }

    private fun goUp() {
        if (pages.isEmpty()) return
        job?.cancel()
        job = null
        unlockAttempt?.cancel()
        unlockAttempt = null
        preview?.close()
        preview = null
        when {
            lockedFolder != null -> {
                lockedFolder = null
                password.text?.clear()
                passwordFolder.text = null
                requireContext().getSystemService(InputMethodManager::class.java)
                    ?.hideSoftInputFromWindow(password.windowToken, 0)
            }
            showingFile -> showingFile = false
            pages.size > 1 -> pages.removeAt(pages.lastIndex).owner?.close()
        }
        renderPage()
    }

    override fun onStop() {
        cryptomatorOwner?.removeLockListener(onCryptomatorLocked)
        cryptomatorOwner = null
        clearBrowser()
        dismissAllowingStateLoss()
        super.onStop()
    }

    private fun clearBrowser() {
        job?.cancel()
        job = null
        unlockAttempt?.cancel()
        unlockAttempt = null
        preview?.close()
        preview = null
        pages.asReversed().forEach { it.owner?.close() }
        pages.clear()
        lockedFolder = null
        showingFile = false
        back.isEnabled = false
        if (::password.isInitialized) password.text?.clear()
        if (::passwordFolder.isInitialized) passwordFolder.text = null
        if (::content.isInitialized) content.removeAllViews()
        (dialog as? AlertDialog)?.setTitle(R.string.solid_explorer_unlock_title)
    }

    private class Page(val title: String, val entries: List<Item>, val owner: AutoCloseable? = null)

    private sealed interface LockedFolder {
        val name: String

        class Root(val path: Path) : LockedFolder {
            override val name: String get() = path.name
        }

        class Cryptomator(val item: Item.Solid) : LockedFolder {
            override val name: String get() = item.name
        }

        class Solid(val item: Item.Cryptomator) : LockedFolder {
            override val name: String get() = item.name
        }
    }

    private sealed interface Item {
        val name: String
        val isDirectory: Boolean
        fun openReader(): RemoteStore.Reader
        fun readTextBytes(): ByteArray

        class Solid(val folder: SolidExplorerFolder, val entry: SolidExplorerFolder.Entry) : Item {
            override val name: String get() = entry.name
            override val isDirectory: Boolean get() = entry.isDirectory
            override fun openReader(): RemoteStore.Reader = folder.openReader(entry)
            override fun readTextBytes(): ByteArray = folder.readFile(entry, TEXT_LIMIT)
        }

        class Cryptomator(val vault: VaultSession, val node: VaultSession.Node) : Item {
            override val name: String get() = node.name
            override val isDirectory: Boolean get() = node.directory
            override fun openReader(): RemoteStore.Reader = vault.openNestedReader(node)

            override fun readTextBytes(): ByteArray = openReader().use { reader ->
                val size = reader.size()
                if (size !in 0..TEXT_LIMIT.toLong()) throw IOException("Text exceeds preview size limit")
                val bytes = ByteArray(size.toInt())
                try {
                    var offset = 0
                    while (offset < bytes.size) {
                        val count = minOf(bytes.size - offset, RemoteStore.MAX_RANGE_BYTES)
                        reader.readFully(offset.toLong(), bytes, offset, count)
                        offset += count
                    }
                    bytes
                } catch (error: Throwable) {
                    bytes.fill(0)
                    throw error
                }
            }
        }
    }

    // A provider may be waiting in a cancellable Binder request before unlock returns.
    private class UnlockAttempt(private val password: CharArray) {
        private var storage: AutoCloseable? = null
        private var cancelled = false

        fun track(opened: AutoCloseable) {
            synchronized(this) {
                if (!cancelled) {
                    storage = opened
                    return
                }
            }
            opened.close()
            throw CancellationException()
        }

        @Synchronized
        fun release() {
            storage = null
        }

        fun cancel() {
            val opened = synchronized(this) {
                cancelled = true
                password.fill('\u0000')
                storage.also { storage = null }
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

        private fun cryptomatorItems(vault: VaultSession, directoryId: String): List<Item> =
            vault.list(directoryId).map { Item.Cryptomator(vault, it) }
                .sortedWith(compareBy<Item> { !it.isDirectory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })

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
