/*
 * Copyright (c) 2026 Cryptomator vault integration contributors.
 */
package me.zhanghai.android.files.cryptomator

import android.app.Dialog
import android.content.DialogInterface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.OsConstants
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.DialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java8.nio.file.Path
import java8.nio.file.AccessDeniedException
import java8.nio.file.NoSuchFileException
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.zhanghai.android.files.R
import me.zhanghai.android.files.provider.document.documentTreeUri
import me.zhanghai.android.files.provider.document.documentUri
import me.zhanghai.android.files.provider.document.isDocumentPath
import me.zhanghai.android.files.provider.linux.LinuxPath
import me.zhanghai.android.files.provider.linux.syscall.SyscallException
import me.zhanghai.android.files.solidexplorer.SolidExplorerFolder
import me.zhanghai.android.files.solidexplorer.SolidExplorerWriteSettings
import me.zhanghai.android.files.util.ParcelableArgs
import me.zhanghai.android.files.util.ParcelableParceler
import me.zhanghai.android.files.util.args
import me.zhanghai.android.files.util.putArgs
import org.deltavault.core.LocalStore
import org.deltavault.core.RemoteStore
import org.deltavault.core.VaultSession
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.Executors

/** Unlocks from a file pane or standalone dialog, keeping credentials out of saved state. */
class CryptomatorUnlockDialogFragment : DialogFragment() {
    private val args by args<Args>()
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val gate = Any()
    private var generation = 0
    private var secret: CharArray? = null
    private var candidateStore: AutoCloseable? = null
    private var candidateSession: AutoCloseable? = null
    private var busy = false
    private var tree: Uri? = null
    private var rootId: String? = null
    private var localRoot: Path? = null
    private val hasStorageAccess: Boolean
        get() = localRoot != null || (tree != null && rootId != null) ||
            (args.root.isCryptomatorPath && !args.root.isLockedCryptomatorPath)
    private lateinit var password: TextInputEditText
    private lateinit var input: TextInputLayout
    private var inlineUnlock: Button? = null
    private var parentSessionOwner: CryptomatorSessions? = null
    private val onParentLocked = Runnable {
        if (args.root.isLockedCryptomatorPath) {
            password.text?.clear()
            cancelCandidate()
            dismissAllowingStateLoss()
        }
    }

    override fun onStart() {
        super.onStart()
        if (args.root.isCryptomatorPath) {
            parentSessionOwner = CryptomatorSessions.get(requireActivity().application).also {
                it.addLockListener(onParentLocked)
            }
            onParentLocked.run()
        }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        createPasswordInput()
        val builder = MaterialAlertDialogBuilder(requireContext())
            .setTitle(if (args.solid) R.string.solid_explorer_unlock_title else R.string.cryptomator_unlock)
            .setView(input)
            .setNegativeButton(android.R.string.cancel) { _, _ -> reportCancelled() }
            .setPositiveButton(R.string.cryptomator_unlock_action, null)
        if (args.solid) builder.setNeutralButton(R.string.solid_explorer_open_raw) { _, _ -> openRaw() }
        return builder.create().apply {
            window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            if (Build.VERSION.SDK_INT >= 31) window?.setHideOverlayWindows(true)
            if (hasStorageAccess) {
                window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
            }
            setOnShowListener {
                getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { unlock() }
                updateButtons()
                password.post { focusPassword() }
            }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        if (showsDialog) return null
        val window = requireActivity().window
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 31) window.setHideOverlayWindows(true)
        createPasswordInput()
        val context = requireContext()
        val spacing = (16 * resources.displayMetrics.density).toInt()
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            addView(LinearLayout(context).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                addView(MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    setText(android.R.string.cancel)
                    setOnClickListener {
                        clearCredentials()
                        reportCancelled()
                        closeInline()
                    }
                })
                addView(MaterialButton(context).apply {
                    setText(R.string.cryptomator_unlock_action)
                    filterTouchesWhenObscured = true
                    setOnClickListener { unlock() }
                    inlineUnlock = this
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = spacing / 2
                })
            })
            if (args.solid) {
                addView(MaterialButton(context, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
                    setText(R.string.solid_explorer_open_raw)
                    setOnClickListener {
                        if (!busy) {
                            openRaw()
                            closeInline()
                        }
                    }
                })
            }
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isFocusableInTouchMode = true
            addView(input)
            actions.setPadding(spacing, 0, spacing, spacing / 4)
            addView(actions, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            requestFocus()
            updateButtons()
            if (arguments?.getBoolean(FOCUS_PASSWORD, true) != false && savedInstanceState == null) {
                post { focusPassword() }
            }
        }
    }

    private fun createPasswordInput() {
        input = TextInputLayout(requireContext()).apply {
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, 0, padding, 0)
            hint = getString(if (args.solid) R.string.solid_explorer_password else R.string.cryptomator_password)
            endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
            isSaveEnabled = false
        }
        password = TextInputEditText(input.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_DONE
            setOnEditorActionListener { _, action, _ ->
                if (action != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
                unlock()
                true
            }
            if (Build.VERSION.SDK_INT >= 26) SecureViews.secure(this)
            else isSaveEnabled = false
        }
        input.addView(password)
        try {
            initializeAccess()
        } catch (error: Exception) {
            input.error = getString(unlockIssue(error) ?: R.string.cryptomator_access_unavailable)
        }
        password.isEnabled = hasStorageAccess
    }

    private fun focusPassword() {
        if (!isResumed || !hasStorageAccess || !password.requestFocus()) return
        password.post {
            if (isResumed && password.hasFocus()) {
                val window = dialog?.window ?: activity?.window ?: return@post
                WindowCompat.getInsetsController(window, password).show(WindowInsetsCompat.Type.ime())
            }
        }
    }

    private fun openRaw() {
        if (!busy && !args.root.isLockedCryptomatorPath) {
            parentFragmentManager.setFragmentResult(RESULT_RAW, Bundle().apply {
                putParcelable(RESULT_PATH, args.root as Parcelable)
            })
        }
    }

    internal fun closeInline() {
        if (showsDialog) return
        clearCredentials()
        dismissAllowingStateLoss()
    }

    private fun reportCancelled() {
        parentFragmentManager.setFragmentResult(RESULT_CANCELLED, Bundle().apply {
            putParcelable(RESULT_PATH, args.root as Parcelable)
        })
    }

    override fun onCancel(dialog: DialogInterface) {
        reportCancelled()
        super.onCancel(dialog)
    }

    private fun initializeAccess() {
        val root = args.root
        if (root.isCryptomatorPath) {
            check(!root.isLockedCryptomatorPath)
            return
        }
        if (root.isDocumentPath) {
            val grantedTree = root.documentTreeUri
            if (requireContext().contentResolver.persistedUriPermissions.none {
                it.uri == grantedTree && it.isReadPermission && (args.solid || it.isWritePermission)
            }) throw SecurityException("Vault permission is missing")
            tree = grantedTree
            rootId = DocumentsContract.getDocumentId(root.documentUri)
        } else {
            check(root is LinuxPath)
            val absolute = root.toAbsolutePath().normalize()
            if (!args.solid) LocalVaultAccess.documentIdForPath(absolute.toString())
            localRoot = absolute
        }
    }

    private fun updateButtons() {
        inlineUnlock?.isEnabled = !busy && hasStorageAccess
        val shown = dialog as? AlertDialog ?: return
        shown.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            setText(R.string.cryptomator_unlock_action)
            isEnabled = !busy && hasStorageAccess
        }
        shown.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled = !busy
        shown.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled = !busy
        isCancelable = !busy
    }

    private fun unlock() {
        if (busy || !isResumed || !hasStorageAccess) return
        val owner = CryptomatorSessions.get(requireActivity().application)
        if (owner.blocksUnlock()) return
        val screenEpoch = owner.screenLockEpoch()
        if (owner.isRootReserved(args.root)) {
            password.text?.clear()
            showFailure(R.string.vault_unlock_backup_running)
            return
        }
        val chars = CharArray(password.text?.length ?: 0)
        for (index in chars.indices) chars[index] = password.text!![index]
        password.text?.clear()
        if (chars.isEmpty()) {
            input.error = getString(
                if (args.solid) R.string.solid_explorer_password_required else R.string.cryptomator_password_required
            )
            return
        }
        val context = requireContext().applicationContext
        // This snapshot belongs to this unlock. Later settings changes affect future sessions.
        val timeout = AutoLockSettings(context).seconds()
        val selectedTree = tree
        val selectedId = rootId
        val selectedLocalRoot = localRoot
        val root = args.root
        val solid = args.solid
        val epoch = synchronized(gate) { secret = chars; generation }
        busy = true
        password.isEnabled = false
        input.error = null
        input.helperText = getString(if (solid) R.string.solid_explorer_unlocking else R.string.cryptomator_unlocking)
        updateButtons()
        io.execute {
            var store: AutoCloseable? = null
            var session: AutoCloseable? = null
            try {
                val storage: AutoCloseable = when {
                    root is CryptomatorPath && solid -> cryptomatorFolderStorage(root)
                    root is CryptomatorPath -> solidExplorerVaultStorage(root)
                    selectedLocalRoot != null -> LocalDocumentTree(selectedLocalRoot.toString())
                    else -> SafDocumentTree(
                        context.contentResolver, checkNotNull(selectedTree), checkNotNull(selectedId),
                        !solid, null
                    )
                }
                store = storage
                synchronized(gate) {
                    if (generation != epoch) throw IOException("Unlock canceled")
                    candidateStore = store
                }
                session = if (solid) {
                    val writeSettings = selectedLocalRoot?.let { SolidExplorerWriteSettings.get(context) }
                    SolidExplorerFolder.unlock(
                        storage as LocalStore.DocumentTree, chars, writeSettings
                    )
                } else {
                    val cryptoStore = (storage as? RemoteStore) ?: LocalStore(storage as LocalStore.DocumentTree)
                    store = cryptoStore
                    synchronized(gate) {
                        if (generation != epoch) throw IOException("Unlock canceled")
                        candidateStore = cryptoStore
                    }
                    VaultSession.unlock(cryptoStore, chars)
                }
                synchronized(gate) {
                    if (generation != epoch) throw IOException("Unlock canceled")
                    candidateSession = session
                }
                val openedStore = store
                val openedSession = session
                main.post {
                    if (generation != epoch || !isResumed || root.isLockedCryptomatorPath ||
                        owner.blocksUnlock() || owner.screenLockEpoch() != screenEpoch) {
                        openedStore.close()
                        openedSession.close()
                        if (generation == epoch && isResumed) clearCredentials()
                        return@post
                    }
                    val entry = if (openedSession is SolidExplorerFolder) {
                        owner.createSolid(root, openedSession, timeout)
                    } else {
                        owner.create(root, openedSession as VaultSession, openedStore as RemoteStore, timeout, null)
                    }
                    if (entry == null) {
                        openedStore.close()
                        openedSession.close()
                        showFailure(R.string.vault_unlock_backup_running.takeIf { owner.isRootReserved(root) })
                        return@post
                    }
                    val path = CryptomatorFileSystemProvider.mount(root, entry)
                    synchronized(gate) { candidateSession = null; candidateStore = null }
                    parentFragmentManager.setFragmentResult(RESULT_KEY, Bundle().apply {
                        putParcelable(RESULT_PATH, path as Parcelable)
                    })
                    if (showsDialog) dismiss() else closeInline()
                }
            } catch (error: Exception) {
                session?.close()
                store?.close()
                val message = unlockIssue(error)
                main.post { if (generation == epoch && isResumed) showFailure(message) }
            } finally {
                synchronized(gate) {
                    chars.fill('\u0000')
                    if (secret === chars) secret = null
                }
            }
        }
    }

    private fun showFailure(message: Int? = null) {
        busy = false
        input.helperText = null
        input.error = getString(message ?: if (args.solid) {
            R.string.solid_explorer_unlock_error
        } else R.string.cryptomator_unlock_failed)
        password.isEnabled = true
        updateButtons()
    }

    override fun onPause() {
        clearCredentials()
        super.onPause()
    }

    override fun onStop() {
        parentSessionOwner?.removeLockListener(onParentLocked)
        parentSessionOwner = null
        super.onStop()
    }

    private fun clearCredentials() {
        if (::password.isInitialized) {
            if (!showsDialog && password.hasFocus()) {
                activity?.window?.let {
                    WindowCompat.getInsetsController(it, password).hide(WindowInsetsCompat.Type.ime())
                }
                password.clearFocus()
            }
            password.text?.clear()
        }
        cancelCandidate()
        if (busy) {
            busy = false
            input.helperText = null
            password.isEnabled = hasStorageAccess
            updateButtons()
        }
    }

    override fun onDestroyView() {
        inlineUnlock = null
        super.onDestroyView()
    }

    private fun cancelCandidate() {
        synchronized(gate) {
            ++generation
            secret?.fill('\u0000')
            secret = null
            candidateStore?.close()
            candidateSession?.close()
            candidateStore = null
            candidateSession = null
        }
    }

    override fun onDestroy() {
        cancelCandidate()
        io.shutdownNow()
        super.onDestroy()
    }

    @Parcelize
    class Args(val root: @WriteWith<ParcelableParceler> Path, val solid: Boolean = false) : ParcelableArgs

    companion object {
        const val RESULT_KEY = "cryptomator.unlock"
        const val RESULT_RAW = "cryptomator.openRaw"
        const val RESULT_CANCELLED = "cryptomator.unlock.cancelled"
        const val RESULT_PATH = "path"
        private const val FOCUS_PASSWORD = "focusPassword"

        internal fun unlockIssue(error: Throwable): Int? {
            for (cause in generateSequence(error) { it.cause }.take(12)) {
                when (cause) {
                    is SecurityException, is AccessDeniedException ->
                        return R.string.vault_unlock_permission_required
                    is NoSuchFileException, is FileNotFoundException ->
                        return R.string.vault_unlock_folder_missing
                    is VaultSession.UnsupportedFormatException ->
                        return R.string.vault_unlock_format_unsupported
                }
                val errno = when (cause) {
                    is ErrnoException -> cause.errno
                    is SyscallException -> cause.errno
                    else -> continue
                }
                when (errno) {
                    OsConstants.EACCES, OsConstants.EPERM -> return R.string.vault_unlock_permission_required
                    OsConstants.ENOENT, OsConstants.ENOTDIR -> return R.string.vault_unlock_folder_missing
                }
            }
            return null
        }
        internal fun show(
            fragment: androidx.fragment.app.Fragment, root: Path, solid: Boolean = false,
            focusPassword: Boolean = true
        ): Boolean {
            if (Build.VERSION.SDK_INT < 26) return false
            val manager = fragment.childFragmentManager
            if (manager.isStateSaved) return false
            val previous = manager.findFragmentByTag(RESULT_KEY) as? CryptomatorUnlockDialogFragment
            val owner = CryptomatorSessions.get(fragment.requireActivity().application)
            if (owner.blocksUnlock()) return false
            owner.hasUnlockedSessions()
            val entry = owner.find(root)
            val mounted = entry?.let {
                try {
                    CryptomatorFileSystemProvider.mount(root, it)
                } catch (error: IllegalStateException) {
                    if (it.isUsable) throw error
                    null
                }
            }
            if (mounted != null) {
                previous?.closeInline()
                manager.setFragmentResult(RESULT_KEY, Bundle().apply {
                    putParcelable(RESULT_PATH, mounted as Parcelable)
                })
                return true
            }
            if (previous != null && !previous.showsDialog && previous.args.root == root && !previous.isRemoving) {
                if (focusPassword && previous.isResumed) previous.focusPassword()
                return true
            }
            val authentication = CryptomatorUnlockDialogFragment().putArgs(Args(root, solid)).apply {
                requireArguments().putBoolean(FOCUS_PASSWORD, focusPassword)
            }
            if (previous?.showsDialog == true) previous.dismissAllowingStateLoss()
            else previous?.closeInline()
            manager.beginTransaction().replace(R.id.vaultUnlockPanel, authentication, RESULT_KEY).commit()
            return true
        }
    }
}
