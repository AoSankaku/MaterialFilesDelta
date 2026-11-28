/*
 * Copyright (c) 2026 Cryptomator vault integration contributors.
 */
package me.zhanghai.android.files.cryptomator

import android.app.Dialog
import android.content.DialogInterface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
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
import androidx.annotation.RequiresApi
import androidx.core.view.isVisible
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
import javax.crypto.Cipher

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
    private var candidateDraft: VaultUnlockCredentials.Draft? = null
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
    private var biometricButton: Button? = null
    private var methodButton: Button? = null
    private lateinit var credentials: VaultUnlockCredentials
    private var credentialId: String? = null
    private var credentialRecord: VaultUnlockCredentials.Record? = null
    private var pendingMode: VaultUnlockMode? = null
    private var biometricSignal: CancellationSignal? = null
    private var biometricCleanup: (() -> Unit)? = null
    private var methodDialog: AlertDialog? = null
    private var bootAttempted = false
    private var parentSessionOwner: CryptomatorSessions? = null
    private val onParentLocked = Runnable {
        if (args.root.isLockedCryptomatorPath || (args.settingsOnly && parentSessionOwner?.find(args.root) == null)) {
            password.text?.clear()
            cancelCandidate()
            dismissAllowingStateLoss()
        }
    }

    override fun onStart() {
        super.onStart()
        if (args.root.isCryptomatorPath || args.settingsOnly) {
            parentSessionOwner = CryptomatorSessions.get(requireActivity().application).also {
                it.addLockListener(onParentLocked)
            }
            onParentLocked.run()
        }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        createPasswordInput()
        val builder = MaterialAlertDialogBuilder(requireContext())
            .setTitle(if (args.settingsOnly) R.string.vault_unlock_method else if (args.solid)
                R.string.solid_explorer_unlock_title else R.string.cryptomator_unlock)
            .setView(LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                addView(input)
                addView(createCredentialActions())
            })
            .setNegativeButton(android.R.string.cancel) { _, _ -> reportCancelled() }
            .setPositiveButton(R.string.cryptomator_unlock_action, null)
        if (args.solid && !args.settingsOnly) builder.setNeutralButton(R.string.solid_explorer_open_raw) { _, _ -> openRaw() }
        return builder.create().apply {
            window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            if (Build.VERSION.SDK_INT >= 31) window?.setHideOverlayWindows(true)
            if (hasStorageAccess && !args.settingsOnly) {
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
            addView(createCredentialActions())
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
            errorIconDrawable = null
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
        credentials = VaultUnlockCredentials(requireContext().applicationContext)
        refreshCredentialRecord()
        try {
            initializeAccess()
        } catch (error: Exception) {
            input.error = getString(unlockIssue(error) ?: R.string.cryptomator_access_unavailable)
        }
        password.isEnabled = hasStorageAccess
    }

    private fun refreshCredentialRecord() {
        val previous = credentialRecord
        try {
            credentialId = credentialId ?: credentials.identity(args.root, args.solid)
            credentialRecord = credentialId?.let(credentials::load)
        } catch (_: Exception) {
            credentialRecord = null
        }
        if (previous?.alias != credentialRecord?.alias || previous?.mode != credentialRecord?.mode) {
            pendingMode = null
            bootAttempted = false
        }
    }

    private fun focusPassword() {
        if (args.settingsOnly && pendingMode == null) return
        if (!args.settingsOnly && (biometricButton?.isVisible == true ||
                credentialRecord?.let(credentials::bootIsUsable) == true)) return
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
        if (args.settingsOnly) return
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
        biometricButton?.apply {
            isVisible = !args.settingsOnly && credentialRecord?.mode == VaultUnlockMode.BIOMETRIC &&
                credentialRecord?.alias != null &&
                credentials.canUseBiometrics()
            isEnabled = !busy && hasStorageAccess && pendingMode == null
        }
        methodButton?.apply {
            isEnabled = !busy && hasStorageAccess
            val mode = if (pendingMode == null && needsBiometricEnrollment())
                R.string.vault_manage_biometric_pending else modeTitle(selectedMode())
            text = getString(R.string.vault_unlock_method_current, getString(mode))
        }
        inlineUnlock?.isEnabled = !busy && hasStorageAccess
        val shown = dialog as? AlertDialog ?: return
        shown.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
            setText(if (args.settingsOnly) R.string.vault_unlock_save_method else R.string.cryptomator_unlock_action)
            isEnabled = !busy && hasStorageAccess && (!args.settingsOnly || pendingMode != null)
        }
        shown.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled = !busy
        shown.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled = !busy
        isCancelable = !busy
    }

    private fun selectedMode() = pendingMode ?: credentialRecord?.mode ?: VaultUnlockMode.PASSWORD

    private fun needsBiometricEnrollment() = credentialRecord?.mode == VaultUnlockMode.BIOMETRIC &&
        credentialRecord?.alias == null

    private fun createCredentialActions() = LinearLayout(requireContext()).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.END
        val margin = (16 * resources.displayMetrics.density).toInt()
        setPadding(margin, 0, margin, 0)
        biometricButton = MaterialButton(context, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
            setText(R.string.vault_unlock_biometric_action)
            filterTouchesWhenObscured = true
            setOnClickListener { unlockWithBiometrics() }
        }.also(::addView)
        methodButton = MaterialButton(context, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
            filterTouchesWhenObscured = true
            setOnClickListener { chooseMethod() }
        }.also(::addView)
        updateButtons()
    }

    private fun chooseMethod() {
        if (busy || !isResumed || methodDialog?.isShowing == true) return
        refreshCredentialRecord()
        updateButtons()
        val options = VaultUnlockMode.entries.map { getString(modeTitle(it)) }.toTypedArray()
        val title = credentialId?.take(8)?.takeIf { credentialRecord != null }?.let {
            getString(R.string.vault_manage_method_reference, it)
        } ?: getString(R.string.vault_unlock_method)
        showMethodDialog(MaterialAlertDialogBuilder(requireContext())
            .setTitle(title)
            .setSingleChoiceItems(options, selectedMode().ordinal) { dialog, which ->
                dialog.dismiss()
                when (val mode = VaultUnlockMode.entries[which]) {
                    VaultUnlockMode.PASSWORD -> forgetCredential()
                    VaultUnlockMode.BIOMETRIC -> {
                        if (credentials.canUseBiometrics()) selectMethod(mode)
                        else showFailure(R.string.vault_unlock_biometric_unavailable)
                    }
                    VaultUnlockMode.UNTIL_RESTART -> {
                        if (credentials.canKeepUntilRestart()) {
                            showMethodDialog(MaterialAlertDialogBuilder(requireContext())
                                .setTitle(R.string.vault_unlock_until_restart)
                                .setMessage(R.string.vault_unlock_until_restart_warning)
                                .setNegativeButton(android.R.string.cancel, null)
                                .setPositiveButton(R.string.vault_unlock_allow) { _, _ -> selectMethod(mode) })
                        } else showFailure(R.string.vault_unlock_screen_lock_required)
                    }
                }
            }.setNegativeButton(android.R.string.cancel, null))
    }

    private fun showMethodDialog(builder: MaterialAlertDialogBuilder) {
        methodDialog = builder.create().also { shown ->
            shown.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            if (Build.VERSION.SDK_INT >= 31) shown.window?.setHideOverlayWindows(true)
            shown.show()
            shown.getButton(AlertDialog.BUTTON_POSITIVE)?.filterTouchesWhenObscured = true
            shown.listView?.filterTouchesWhenObscured = true
        }
    }

    private fun selectMethod(mode: VaultUnlockMode) {
        pendingMode = mode
        input.error = null
        input.helperText = getString(R.string.vault_unlock_method_verify_password)
        updateButtons()
        password.post { focusPassword() }
    }

    private fun forgetCredential() {
        try {
            credentialId = credentials.identity(args.root, args.solid)
            credentialId?.let(credentials::forget)
            credentialRecord = null
            pendingMode = null
            val owner = CryptomatorSessions.get(requireActivity().application)
            owner.setUnlockCredential(owner.find(args.root), null, false)
            input.error = null
            input.helperText = null
            updateButtons()
            if (args.settingsOnly) dismiss()
        } catch (error: Exception) {
            if (error is VaultUnlockCredentials.RestrictionIncomplete) {
                credentialId?.let { CryptomatorSessions.get(requireActivity().application).onSavedUnlockRestricted(it) }
            }
            showFailure(R.string.vault_unlock_method_save_failed)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!::credentials.isInitialized) return
        refreshCredentialRecord()
        updateButtons()
        val id = credentialId ?: return
        val record = credentialRecord ?: return
        if (args.settingsOnly || bootAttempted || busy || !hasStorageAccess || pendingMode != null ||
            !credentials.bootIsUsable(record)) return
        bootAttempted = true
        try {
            val chars = credentials.decrypt(id, record, credentials.decryptCipher(record))
            startUnlock(chars, SavedUnlock(id, record))
        } catch (_: Exception) {
            showFailure(R.string.vault_unlock_saved_unavailable)
        }
    }

    private fun unlockWithBiometrics() {
        if (Build.VERSION.SDK_INT < 30 || busy || !isResumed || !hasStorageAccess) return
        refreshCredentialRecord()
        updateButtons()
        val id = credentialId ?: return
        val record = credentialRecord?.takeIf { it.mode == VaultUnlockMode.BIOMETRIC && it.alias != null } ?: return
        try {
            authenticate(credentials.decryptCipher(record), {}) { cipher ->
                val chars = credentials.decrypt(id, record, cipher)
                startUnlock(chars, SavedUnlock(id, record))
            }
        } catch (_: Exception) {
            showFailure(R.string.vault_unlock_saved_unavailable)
        }
    }

    @RequiresApi(30)
    private fun authenticate(cipher: Cipher, cleanup: () -> Unit, success: (Cipher) -> Unit) {
        val owner = CryptomatorSessions.get(requireActivity().application)
        val epoch = owner.screenLockEpoch()
        val signal = CancellationSignal()
        biometricSignal = signal
        biometricCleanup = cleanup
        busy = true
        updateButtons()
        try {
            authenticateVaultCipher(requireContext(), getString(R.string.vault_unlock_biometric_action), cipher, signal) { result ->
                if (biometricSignal !== signal) return@authenticateVaultCipher
                if (result == null || !isResumed || owner.screenLockEpoch() != epoch || owner.blocksUnlock()) {
                    finishBiometric(signal)
                    return@authenticateVaultCipher
                }
                biometricSignal = null
                biometricCleanup = null
                busy = false
                try {
                    success(result)
                } catch (_: Exception) {
                    cleanup()
                    showFailure(R.string.vault_unlock_saved_unavailable)
                }
            }
        } catch (error: Exception) {
            finishBiometric(signal)
            throw error
        }
    }

    private fun finishBiometric(signal: CancellationSignal) {
        if (biometricSignal !== signal) return
        biometricSignal = null
        biometricCleanup?.invoke()
        biometricCleanup = null
        signal.cancel()
        busy = false
        updateButtons()
    }

    private fun unlock() {
        if (busy || !isResumed || !hasStorageAccess) return
        refreshCredentialRecord()
        if (args.settingsOnly && pendingMode == null) return
        val chars = CharArray(password.text?.length ?: 0)
        for (index in chars.indices) chars[index] = password.text!![index]
        password.text?.clear()
        if (chars.isEmpty()) {
            input.error = getString(
                if (args.solid) R.string.solid_explorer_password_required else R.string.cryptomator_password_required
            )
            return
        }
        val mode = when {
            pendingMode == VaultUnlockMode.BIOMETRIC -> VaultUnlockMode.BIOMETRIC
            pendingMode == null && needsBiometricEnrollment() && credentials.canUseBiometrics() ->
                VaultUnlockMode.BIOMETRIC
            else -> selectedMode().takeIf { it == VaultUnlockMode.UNTIL_RESTART }
        }
        if (mode == VaultUnlockMode.BIOMETRIC && Build.VERSION.SDK_INT >= 30) {
            var draft: VaultUnlockCredentials.Draft? = null
            try {
                val id = checkNotNull(credentials.identity(args.root, args.solid, create = true))
                val enrollment = credentials.prepare(id, mode).also { draft = it }
                authenticate(enrollment.cipher, { chars.fill('\u0000'); enrollment.close() }) {
                    startUnlock(chars, saveMode = mode, enrollment = Enrollment(id, enrollment))
                }
            } catch (_: Exception) {
                chars.fill('\u0000')
                draft?.close()
                showFailure(R.string.vault_unlock_method_save_failed)
            }
            return
        }
        startUnlock(chars, saveMode = mode)
    }

    private data class SavedUnlock(val id: String, val record: VaultUnlockCredentials.Record)
    private data class Enrollment(val id: String, val draft: VaultUnlockCredentials.Draft)

    private fun startUnlock(
        chars: CharArray,
        saved: SavedUnlock? = null,
        saveMode: VaultUnlockMode? = null,
        enrollment: Enrollment? = null
    ) {
        val owner = CryptomatorSessions.get(requireActivity().application)
        val settingsEntry = if (args.settingsOnly) owner.find(args.root) else null
        val screenEpoch = owner.screenLockEpoch()
        val reserved = owner.isRootReserved(args.root)
        if (!isResumed || owner.blocksUnlock() || reserved ||
            (args.settingsOnly && !owner.canConfigureUnlock(settingsEntry))) {
            chars.fill('\u0000')
            enrollment?.draft?.close()
            showFailure(if (reserved) R.string.vault_unlock_backup_running else R.string.vault_unlock_saved_unavailable)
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
        val epoch = synchronized(gate) {
            secret = chars
            candidateDraft = enrollment?.draft
            generation
        }
        busy = true
        password.isEnabled = false
        input.error = null
        input.helperText = getString(if (solid) R.string.solid_explorer_unlocking else R.string.cryptomator_unlocking)
        updateButtons()
        io.execute {
            var store: AutoCloseable? = null
            var session: AutoCloseable? = null
            var prepared = enrollment
            var handedOff = false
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
                val binding = proofBinding(saved?.id ?: "settings")
                if (saved != null) {
                    val proof = checkNotNull(saved.record.proof)
                    verifyProof(session, binding, proof)
                }
                if (settingsEntry != null) {
                    val active = settingsEntry.solidFolder ?: settingsEntry.session
                    verifyProof(checkNotNull(active), binding, sealProof(session, binding))
                }
                var couldNotSave = false
                val newRecord = if (saveMode != null) {
                    try {
                        val request = prepared ?: run {
                            val id = checkNotNull(credentials.identity(root, solid, create = true))
                            Enrollment(id, credentials.prepare(id, saveMode)).also { prepared = it }
                        }
                        synchronized(gate) {
                            if (generation != epoch) throw IOException("Unlock canceled")
                            candidateDraft = request.draft
                        }
                        request.draft.encrypt(chars, sealProof(session, proofBinding(request.id)))
                            .withLabel(VaultUnlockCredentials.displayName(root))
                    } catch (_: Exception) {
                        couldNotSave = true
                        null
                    }
                } else null
                val openedStore = store
                val openedSession = session
                val preparedCredential = prepared
                main.post {
                    if (generation != epoch || !isResumed || root.isLockedCryptomatorPath ||
                        owner.blocksUnlock() || owner.screenLockEpoch() != screenEpoch) {
                        openedStore.close()
                        openedSession.close()
                        preparedCredential?.draft?.close()
                        if (generation == epoch && isResumed) clearCredentials()
                        return@post
                    }
                    if ((saved != null && !savedStillUsable(saved)) ||
                        (settingsEntry != null && (!owner.canConfigureUnlock(settingsEntry) ||
                            owner.find(root) !== settingsEntry))) {
                        cancelCandidate()
                        showFailure(R.string.vault_unlock_saved_unavailable)
                        return@post
                    }
                    val entry = settingsEntry ?: if (openedSession is SolidExplorerFolder) {
                        owner.createSolid(root, openedSession, timeout)
                    } else {
                        owner.create(root, openedSession as VaultSession, openedStore as RemoteStore, timeout, null)
                    }
                    if (entry == null || !owner.canConfigureUnlock(entry)) {
                        if (entry != null && settingsEntry == null) owner.revoke(entry, true)
                        cancelCandidate()
                        showFailure(R.string.vault_unlock_backup_running.takeIf { owner.isRootReserved(root) })
                        return@post
                    }
                    if (settingsEntry == null) owner.setUnlockCredential(entry, credentialId, false)
                    try {
                        if (newRecord != null && preparedCredential != null) {
                            credentials.save(preparedCredential.id, newRecord, preparedCredential.draft)
                            credentialId = preparedCredential.id
                            credentialRecord = newRecord
                            owner.setUnlockCredential(entry, preparedCredential.id,
                                newRecord.mode == VaultUnlockMode.UNTIL_RESTART)
                        } else if (saved?.record?.mode == VaultUnlockMode.UNTIL_RESTART) {
                            owner.setUnlockCredential(entry, saved.id, true)
                        }
                    } catch (_: Exception) {
                        couldNotSave = true
                    } finally {
                        preparedCredential?.draft?.close()
                    }
                    if (settingsEntry == null && newRecord == null && credentialRecord != null) {
                        credentialId?.let { runCatching { credentials.rememberDisplayName(it, root) } }
                    }
                    synchronized(gate) { candidateSession = null; candidateStore = null; candidateDraft = null }
                    if (settingsEntry != null) {
                        openedStore.close()
                        openedSession.close()
                        if (couldNotSave || newRecord == null) showFailure(R.string.vault_unlock_method_save_failed)
                        else dismiss()
                        return@post
                    }
                    if (couldNotSave) {
                        android.widget.Toast.makeText(context, R.string.vault_unlock_method_save_failed,
                            android.widget.Toast.LENGTH_LONG).show()
                    }
                    val path = CryptomatorFileSystemProvider.mount(root, entry)
                    parentFragmentManager.setFragmentResult(RESULT_KEY, Bundle().apply {
                        putParcelable(RESULT_PATH, path as Parcelable)
                    })
                    if (showsDialog) dismiss() else closeInline()
                }
                handedOff = true
            } catch (error: Exception) {
                session?.close()
                store?.close()
                val message = unlockIssue(error) ?: R.string.vault_unlock_saved_unavailable.takeIf { saved != null }
                main.post { if (generation == epoch && isResumed) showFailure(message) }
            } finally {
                if (!handedOff) prepared?.draft?.close()
                synchronized(gate) {
                    chars.fill('\u0000')
                    if (secret === chars) secret = null
                }
            }
        }
    }

    private fun savedStillUsable(saved: SavedUnlock): Boolean = runCatching {
        credentials.load(saved.id)?.alias == saved.record.alias &&
            (saved.record.mode != VaultUnlockMode.UNTIL_RESTART || credentials.bootIsUsable(saved.record))
    }.getOrDefault(false)

    private fun proofBinding(id: String) = "material-files:vault-unlock-proof:$id".toByteArray(Charsets.US_ASCII)

    private fun sealProof(session: AutoCloseable, binding: ByteArray): ByteArray =
        if (session is SolidExplorerFolder) session.sealPaneState(binding, byteArrayOf())
        else (session as VaultSession).sealPaneState(binding, byteArrayOf())

    private fun verifyProof(session: AutoCloseable, binding: ByteArray, proof: ByteArray) {
        val clear = if (session is SolidExplorerFolder) session.openPaneState(binding, proof)
        else (session as VaultSession).openPaneState(binding, proof)
        try { check(clear.isEmpty()) } finally { clear.fill(0) }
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
        biometricSignal?.let(::finishBiometric)
        methodDialog?.dismiss()
        methodDialog = null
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
        biometricButton = null
        methodButton = null
        super.onDestroyView()
    }

    private fun cancelCandidate() {
        synchronized(gate) {
            ++generation
            secret?.fill('\u0000')
            secret = null
            candidateStore?.close()
            candidateSession?.close()
            candidateDraft?.close()
            candidateStore = null
            candidateSession = null
            candidateDraft = null
        }
    }

    override fun onDestroy() {
        cancelCandidate()
        io.shutdownNow()
        super.onDestroy()
    }

    @Parcelize
    class Args(val root: @WriteWith<ParcelableParceler> Path, val solid: Boolean = false,
               val settingsOnly: Boolean = false) : ParcelableArgs

    companion object {
        const val RESULT_KEY = "cryptomator.unlock"
        const val RESULT_RAW = "cryptomator.openRaw"
        const val RESULT_CANCELLED = "cryptomator.unlock.cancelled"
        const val RESULT_PATH = "path"
        private const val FOCUS_PASSWORD = "focusPassword"

        private fun modeTitle(mode: VaultUnlockMode) = when (mode) {
            VaultUnlockMode.PASSWORD -> R.string.vault_unlock_password_only
            VaultUnlockMode.BIOMETRIC -> R.string.vault_unlock_biometric
            VaultUnlockMode.UNTIL_RESTART -> R.string.vault_unlock_until_restart
        }

        internal fun showSettings(fragment: androidx.fragment.app.Fragment, root: Path, solid: Boolean) {
            val manager = fragment.childFragmentManager
            val tag = "vault.unlock.settings"
            if (manager.isStateSaved || manager.findFragmentByTag(tag) != null) return
            CryptomatorUnlockDialogFragment().putArgs(Args(root, solid, settingsOnly = true)).show(manager, tag)
        }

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
