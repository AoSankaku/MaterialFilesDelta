/*
 * Copyright (c) 2026 Cryptomator vault integration contributors.
 */
package me.zhanghai.android.files.cryptomator

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import android.provider.DocumentsContract
import android.text.InputType
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java8.nio.file.Path
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.zhanghai.android.files.R
import me.zhanghai.android.files.provider.document.documentTreeUri
import me.zhanghai.android.files.provider.document.documentUri
import me.zhanghai.android.files.provider.document.isDocumentPath
import me.zhanghai.android.files.util.ParcelableArgs
import me.zhanghai.android.files.util.ParcelableParceler
import me.zhanghai.android.files.util.args
import me.zhanghai.android.files.util.putArgs
import org.deltavault.core.LocalStore
import org.deltavault.core.VaultSession
import java.io.IOException
import java.util.concurrent.Executors

/** Passwords and unlock candidates live only as long as this foreground modal. */
class CryptomatorUnlockDialogFragment : DialogFragment() {
    private val args by args<Args>()
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val gate = Any()
    private var generation = 0
    private var secret: CharArray? = null
    private var candidateStore: LocalStore? = null
    private var candidateSession: VaultSession? = null
    private var busy = false
    private var tree: Uri? = null
    private var rootId: String? = null
    private var expectedTree: Uri? = null
    private lateinit var password: TextInputEditText
    private lateinit var input: TextInputLayout

    private val grantLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) {
            dismiss()
            return@registerForActivityResult
        }
        try {
            tree = LocalVaultAccess.acceptGrant(
                requireContext(), checkNotNull(expectedTree), result.data ?: Intent()
            )
            rootId = DocumentsContract.getTreeDocumentId(tree)
            input.error = null
            password.isEnabled = true
            password.requestFocus()
            updateButtons()
        } catch (_: Exception) {
            input.error = getString(R.string.cryptomator_grant_exact_root)
        }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        input = TextInputLayout(requireContext()).apply {
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, 0, padding, 0)
            hint = getString(R.string.cryptomator_password)
            endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
            isSaveEnabled = false
        }
        password = TextInputEditText(input.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
            isSaveEnabled = false
            if (Build.VERSION.SDK_INT >= 26) importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        input.addView(password)
        try {
            initializeAccess()
        } catch (_: Exception) {
            input.error = getString(R.string.cryptomator_access_unavailable)
        }
        password.isEnabled = tree != null
        return MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.cryptomator_unlock)
            .setView(input)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.cryptomator_unlock_action, null)
            .create().apply {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                if (Build.VERSION.SDK_INT >= 31) window?.setHideOverlayWindows(true)
                setOnShowListener {
                    getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        if (tree == null) expectedTree?.let { grantLauncher.launch(LocalVaultAccess.pickerIntent(it)) }
                        else unlock()
                    }
                    updateButtons()
                    if (tree != null) password.requestFocus()
                }
            }
    }

    private fun initializeAccess() {
        val root = args.root
        if (root.isDocumentPath) {
            val grantedTree = root.documentTreeUri
            check(requireContext().contentResolver.persistedUriPermissions.any {
                it.uri == grantedTree && it.isReadPermission && it.isWritePermission
            })
            tree = grantedTree
            rootId = DocumentsContract.getDocumentId(root.documentUri)
        } else {
            val expected = LocalVaultAccess.expectedTree(root)
            expectedTree = expected
            tree = LocalVaultAccess.findGrantedTree(requireContext(), expected)
            rootId = tree?.let(DocumentsContract::getTreeDocumentId)
        }
    }

    private fun updateButtons() {
        val shown = dialog as? AlertDialog ?: return
        shown.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            setText(if (tree == null) R.string.cryptomator_grant_access else R.string.cryptomator_unlock_action)
            isEnabled = !busy && (tree != null || expectedTree != null)
        }
        shown.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled = !busy
        isCancelable = !busy
    }

    private fun unlock() {
        if (busy || !isResumed) return
        val chars = CharArray(password.text?.length ?: 0)
        for (index in chars.indices) chars[index] = password.text!![index]
        password.text?.clear()
        if (chars.isEmpty()) {
            input.error = getString(R.string.cryptomator_password_required)
            return
        }
        val context = requireContext().applicationContext
        val owner = CryptomatorSessions.get(requireActivity().application)
        // This snapshot belongs to this unlock. Later settings changes affect future sessions.
        val timeout = AutoLockSettings(context).seconds()
        val selectedTree = checkNotNull(tree)
        val selectedId = checkNotNull(rootId)
        val epoch = synchronized(gate) { secret = chars; generation }
        busy = true
        password.isEnabled = false
        input.error = null
        input.helperText = getString(R.string.cryptomator_unlocking)
        updateButtons()
        io.execute {
            var store: LocalStore? = null
            var session: VaultSession? = null
            try {
                store = LocalStore(SafDocumentTree(context.contentResolver, selectedTree, selectedId))
                synchronized(gate) {
                    if (generation != epoch) throw IOException("Unlock canceled")
                    candidateStore = store
                }
                session = VaultSession.unlock(store, chars)
                synchronized(gate) {
                    if (generation != epoch) throw IOException("Unlock canceled")
                    candidateSession = session
                }
                val openedStore = store
                val openedSession = session
                main.post {
                    if (generation != epoch || !isResumed) {
                        openedStore.close()
                        openedSession.close()
                        return@post
                    }
                    val entry = owner.create(args.root, openedSession, openedStore, timeout, null)
                    if (entry == null) {
                        openedStore.close()
                        openedSession.close()
                        showFailure()
                        return@post
                    }
                    val path = CryptomatorFileSystemProvider.mount(args.root, entry)
                    synchronized(gate) { candidateSession = null; candidateStore = null }
                    parentFragmentManager.setFragmentResult(RESULT_KEY, Bundle().apply {
                        putParcelable(RESULT_PATH, path as Parcelable)
                    })
                    dismiss()
                }
            } catch (_: Exception) {
                session?.close()
                store?.close()
                main.post { if (generation == epoch && isResumed) showFailure() }
            } finally {
                synchronized(gate) {
                    chars.fill('\u0000')
                    if (secret === chars) secret = null
                }
            }
        }
    }

    private fun showFailure() {
        busy = false
        input.helperText = null
        input.error = getString(R.string.cryptomator_unlock_failed)
        password.isEnabled = true
        updateButtons()
    }

    override fun onStop() {
        password.text?.clear()
        cancelCandidate()
        if (busy) showFailure()
        super.onStop()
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
    class Args(val root: @WriteWith<ParcelableParceler> Path) : ParcelableArgs

    companion object {
        const val RESULT_KEY = "cryptomator.unlock"
        const val RESULT_PATH = "path"
        fun show(fragment: androidx.fragment.app.Fragment, root: Path) {
            if (Build.VERSION.SDK_INT < 26) return
            val manager = fragment.parentFragmentManager
            if (manager.isStateSaved || manager.findFragmentByTag(RESULT_KEY) != null) return
            val owner = CryptomatorSessions.get(fragment.requireActivity().application)
            owner.hasUnlockedSessions()
            val entry = owner.find(root)
            if (entry != null) {
                manager.setFragmentResult(RESULT_KEY, Bundle().apply {
                    putParcelable(RESULT_PATH, CryptomatorFileSystemProvider.mount(root, entry) as Parcelable)
                })
                return
            }
            CryptomatorUnlockDialogFragment().putArgs(Args(root)).show(manager, RESULT_KEY)
        }
    }
}
