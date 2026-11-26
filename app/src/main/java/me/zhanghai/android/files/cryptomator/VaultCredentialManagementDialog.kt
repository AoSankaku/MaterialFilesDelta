package me.zhanghai.android.files.cryptomator

import android.app.Dialog
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.view.WindowManager
import android.widget.ArrayAdapter
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.zhanghai.android.files.R
import me.zhanghai.android.files.util.showToast

/** Manages saved unlock methods without opening vault contents. */
class VaultCredentialManagementDialog : DialogFragment() {
    private lateinit var credentials: VaultUnlockCredentials
    private var entries = emptyList<VaultUnlockCredentials.Managed>()
    private var actions: AlertDialog? = null
    private var confirmation: CancellationSignal? = null
    private var draft: VaultUnlockCredentials.Draft? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        credentials = VaultUnlockCredentials(requireContext().applicationContext)
        entries = savedEntries()
        return MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.vault_manage_title)
            .setNegativeButton(android.R.string.cancel, null)
            .apply {
                if (entries.isEmpty()) setMessage(R.string.vault_manage_empty)
                else setAdapter(entryAdapter(), null)
            }
            .create().also(::protect)
    }

    override fun onStart() {
        super.onStart()
        (dialog as? AlertDialog)?.listView?.apply {
            filterTouchesWhenObscured = true
            setOnItemClickListener { _, _, position, _ ->
                if (confirmation == null && actions?.isShowing != true) entries.getOrNull(position)?.let(::showActions)
            }
        }
    }

    override fun onPause() {
        cancelConfirmation()
        actions?.dismiss()
        actions = null
        super.onPause()
    }

    private fun savedEntries() = credentials.listSaved().sortedWith(
        compareBy<VaultUnlockCredentials.Managed> { it.record.label.orEmpty() }.thenBy { it.id }
    )

    private fun entryAdapter() = ArrayAdapter(requireContext(), android.R.layout.simple_list_item_1,
        entries.map { "${title(it)}\n${getString(status(it.record))}" })

    private fun refreshList() {
        entries = savedEntries()
        if (entries.isEmpty()) dismissAllowingStateLoss()
        else (dialog as? AlertDialog)?.listView?.adapter = entryAdapter()
    }

    private fun title(entry: VaultUnlockCredentials.Managed): String =
        getString(R.string.vault_manage_label_reference, entry.record.label ?: getString(R.string.vault_manage_vault),
            entry.reference)

    private fun status(record: VaultUnlockCredentials.Record): Int = when (record.mode) {
        VaultUnlockMode.BIOMETRIC -> if (record.alias == null) R.string.vault_manage_biometric_pending
            else R.string.vault_unlock_biometric
        VaultUnlockMode.UNTIL_RESTART -> if (record.alias == null) R.string.vault_manage_restart_expired
            else R.string.vault_unlock_until_restart
        VaultUnlockMode.PASSWORD -> R.string.vault_unlock_password_only
    }

    private fun showActions(entry: VaultUnlockCredentials.Managed) {
        val canRestrictToBiometric = Build.VERSION.SDK_INT >= 30 && entry.record.mode == VaultUnlockMode.UNTIL_RESTART
        val canConvertNow = canRestrictToBiometric && credentials.bootIsUsable(entry.record) &&
            credentials.canUseBiometrics()
        val explanation = when {
            canConvertNow -> R.string.vault_manage_actions_biometric
            canRestrictToBiometric -> R.string.vault_manage_actions_enroll
            else -> R.string.vault_manage_actions_delete
        }
        actions = MaterialAlertDialogBuilder(requireContext())
            .setTitle(title(entry))
            .setMessage(getString(R.string.vault_manage_action_body, getString(status(entry.record)), getString(explanation)))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.vault_manage_delete) { _, _ ->
                restrict(entry, R.string.vault_manage_deleted) { credentials.removeSaved(entry) }
            }
            .apply {
                if (canRestrictToBiometric) setNeutralButton(R.string.vault_manage_require_biometrics) { _, _ ->
                    if (canConvertNow && Build.VERSION.SDK_INT >= 30) convertWithBiometricConfirmation(entry)
                    else restrict(entry, R.string.vault_manage_enrollment_required) {
                        credentials.requireBiometrics(entry, null)
                    }
                }
            }
            .create().also { shown ->
                protect(shown)
                shown.show()
                shown.getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
                shown.getButton(AlertDialog.BUTTON_NEUTRAL)?.filterTouchesWhenObscured = true
            }
    }

    @RequiresApi(30)
    private fun convertWithBiometricConfirmation(entry: VaultUnlockCredentials.Managed) {
        val sessions = CryptomatorSessions.forApplication(requireActivity().application)
        val epoch = sessions.screenLockEpoch()
        val signal = CancellationSignal()
        try {
            val key = credentials.prepare(entry.id, VaultUnlockMode.BIOMETRIC)
            draft = key
            confirmation = signal
            isCancelable = false
            authenticateVaultCipher(requireContext(), getString(R.string.vault_manage_require_biometrics),
                key.cipher, signal) { checked ->
                if (confirmation !== signal) return@authenticateVaultCipher
                try {
                    if (checked != null && isResumed && sessions.screenLockEpoch() == epoch && !sessions.blocksUnlock()) {
                        restrict(entry, R.string.vault_manage_changed) { credentials.requireBiometrics(entry, key) }
                    }
                } finally {
                    cancelConfirmation()
                }
            }
        } catch (_: Exception) {
            cancelConfirmation()
            context?.showToast(R.string.vault_manage_failed)
        }
    }

    private fun cancelConfirmation() {
        val signal = confirmation
        confirmation = null
        signal?.cancel()
        draft?.close()
        draft = null
        isCancelable = true
    }

    private fun restrict(entry: VaultUnlockCredentials.Managed, message: Int, action: () -> Unit) {
        if (!isResumed) return
        val context = requireContext()
        val sessions = CryptomatorSessions.forApplication(requireActivity().application)
        try {
            action()
            val waiting = sessions.onSavedUnlockRestricted(entry.id)
            context.showToast(if (waiting) R.string.vault_manage_lock_pending else message)
        } catch (_: VaultUnlockCredentials.EnrollmentRequired) {
            showEnrollmentFallback(entry)
            return
        } catch (_: VaultUnlockCredentials.RestrictionIncomplete) {
            sessions.onSavedUnlockRestricted(entry.id)
            context.showToast(R.string.vault_manage_failed)
        } catch (_: Exception) {
            context.showToast(R.string.vault_manage_failed)
        }
        refreshList()
    }

    private fun showEnrollmentFallback(entry: VaultUnlockCredentials.Managed) {
        actions = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.vault_manage_require_biometrics)
            .setMessage(R.string.vault_manage_actions_enroll)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.vault_manage_require_biometrics) { _, _ ->
                restrict(entry, R.string.vault_manage_enrollment_required) {
                    credentials.requireBiometrics(entry, null)
                }
            }
            .create().also { shown ->
                protect(shown)
                shown.show()
                shown.getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
            }
    }

    private fun protect(dialog: AlertDialog) {
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 31) dialog.window?.setHideOverlayWindows(true)
    }
}
