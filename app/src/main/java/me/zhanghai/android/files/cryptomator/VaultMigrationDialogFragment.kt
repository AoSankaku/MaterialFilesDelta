/* Copyright (c) 2026 Cryptomator vault integration contributors. */

package me.zhanghai.android.files.cryptomator

import android.app.Dialog
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.nio.charset.StandardCharsets
import java8.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.zhanghai.android.files.R
import me.zhanghai.android.files.filelist.FileListActivity
import me.zhanghai.android.files.util.ParcelableArgs
import me.zhanghai.android.files.util.ParcelableParceler
import me.zhanghai.android.files.util.args
import me.zhanghai.android.files.util.putArgs

/** Collects a destination and new credentials for a verified, encrypted copy. */
class VaultMigrationDialogFragment : DialogFragment() {
    private val args by args<Args>()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var destinationButton: Button
    private lateinit var destinationText: TextView
    private lateinit var nameField: TextInputEditText
    private lateinit var passwordField: TextInputEditText
    private lateinit var confirmationField: TextInputEditText
    private lateinit var status: TextView
    private var destination: Path? = null
    private var busy = false
    private var operation: Job? = null

    private val destinationPicker = registerForActivityResult(FileListActivity.OpenDirectoryContract()) {
        if (it == null) return@registerForActivityResult
        val source = args.source
        if (!isAvailable(source)) {
            status.setText(R.string.vault_migration_locked)
        } else if (!VaultMigration.supportsDestination(it, source)) {
            status.setText(R.string.vault_migration_destination_invalid)
        } else {
            destination = it
            destinationText.text = it.toString()
            status.setText(R.string.vault_migration_description)
        }
        updateControls()
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val context = requireContext()
        val padding = (24 * resources.displayMetrics.density + 0.5f).toInt()
        val form = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, padding / 2)
        }
        status = TextView(context).apply {
            text = getString(R.string.vault_migration_description)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        form.addView(status)
        destinationButton = Button(context).apply {
            setText(R.string.vault_migration_choose_destination)
            setOnClickListener {
                val source = args.source
                if (isAvailable(source)) {
                    destinationPicker.launch(destination ?: source.cryptomatorVaultRoot.parent)
                } else {
                    status.setText(R.string.vault_migration_locked)
                }
            }
        }
        form.addView(destinationButton)
        destinationText = TextView(context)
        destinationText.text = destination?.toString()
        form.addView(destinationText)
        nameField = addField(form, R.string.vault_migration_name, false)
        passwordField = addField(form, R.string.cryptomator_password_hint, true)
        confirmationField = addField(form, R.string.cryptomator_confirm_password_hint, true)

        return MaterialAlertDialogBuilder(context)
            .setTitle(R.string.vault_migration_title)
            .setView(ScrollView(context).apply { addView(form) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.vault_migration_action, null)
            .create().apply {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                if (Build.VERSION.SDK_INT >= 31) window?.setHideOverlayWindows(true)
                setOnShowListener {
                    getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { submit() }
                    updateControls()
                }
            }
    }

    private fun addField(form: LinearLayout, label: Int, secret: Boolean): TextInputEditText {
        val layout = TextInputLayout(form.context).apply {
            hint = getString(label)
            isSaveEnabled = false
            if (secret) {
                endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
                errorIconDrawable = null
            }
        }
        val edit = TextInputEditText(layout.context).apply {
            inputType = if (secret) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            isSaveEnabled = false
            if (secret) SecureViews.secure(this)
        }
        layout.addView(edit)
        form.addView(layout)
        return edit
    }

    private fun submit() {
        if (busy || !isResumed) return
        val source = args.source
        if (!isAvailable(source)) {
            status.setText(R.string.vault_migration_locked)
            return
        }
        val parent = destination
        if (parent == null || !VaultMigration.supportsDestination(parent, source)) {
            status.setText(R.string.vault_migration_destination_invalid)
            return
        }
        val name = nameField.text?.toString()?.trim().orEmpty()
        if (!validName(name)) {
            nameField.error = getString(R.string.vault_migration_name_invalid)
            return
        }
        val password = passwordField.text ?: return
        val confirmation = confirmationField.text ?: return
        if (password.length < 8) {
            passwordField.error = getString(R.string.cryptomator_password_too_short)
            return
        }
        if (password.length != confirmation.length || password.indices.any { password[it] != confirmation[it] }) {
            confirmationField.error = getString(R.string.cryptomator_password_mismatch)
            return
        }
        val secret = CharArray(password.length) { password[it] }
        wipeFields()
        val fileOperation = CryptomatorSessions.get(requireActivity().application).beginFileOperation()
        busy = true
        updateControls()
        status.setText(R.string.vault_migration_scanning)
        val control = VaultTreeTransaction.Control { stage ->
            val label = when (stage) {
                1 -> R.string.vault_migration_writing
                2 -> R.string.vault_migration_verifying
                else -> R.string.vault_migration_scanning
            }
            main.post { if (busy && isResumed) status.setText(label) }
        }
        operation = lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val result = runInterruptible(Dispatchers.IO) {
                    VaultMigration.copy(source, parent, name, secret, control)
                }
                val context = requireContext()
                Toast.makeText(
                    context,
                    getString(R.string.vault_migration_complete, result.files, result.directories),
                    Toast.LENGTH_LONG
                ).show()
                dismiss()
            } catch (e: CancellationException) {
                throw e
            } catch (e: VaultTreeTransaction.StageFailure) {
                status.text = getString(R.string.vault_migration_stage_retained, e.stageName)
            } catch (_: Exception) {
                status.setText(R.string.vault_migration_failed)
            } finally {
                secret.fill('\u0000')
                fileOperation.close()
                busy = false
                updateControls()
            }
        }
    }

    private fun updateControls() {
        if (!::destinationButton.isInitialized) return
        destinationButton.isEnabled = !busy
        nameField.isEnabled = !busy
        passwordField.isEnabled = !busy
        confirmationField.isEnabled = !busy
        (dialog as? AlertDialog)?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled =
            destination != null && !busy
    }

    private fun wipeFields() {
        if (::passwordField.isInitialized) passwordField.text?.clear()
        if (::confirmationField.isInitialized) confirmationField.text?.clear()
    }

    override fun onStop() {
        operation?.cancel()
        wipeFields()
        super.onStop()
    }

    @Parcelize
    private class Args(val source: @WriteWith<ParcelableParceler> Path) : ParcelableArgs

    companion object {
        private const val TAG = "vault-migration"

        fun isAvailable(path: Path): Boolean =
            Build.VERSION.SDK_INT >= 29 && VaultMigration.supportsSource(path)

        fun show(fragment: Fragment, sourceMountRoot: Path) {
            val manager = fragment.childFragmentManager
            if (manager.isStateSaved || manager.findFragmentByTag(TAG) != null ||
                !isAvailable(sourceMountRoot)
            ) return
            VaultMigrationDialogFragment().putArgs(Args(sourceMountRoot)).show(manager, TAG)
        }

        private fun validName(name: String): Boolean =
            name.isNotEmpty() && name != "." && name != ".." &&
                !name.endsWith(".sec", ignoreCase = true) &&
                name.toByteArray(StandardCharsets.UTF_8).size <= 255 &&
                name.none { it == '/' || it == '\\' || it.isISOControl() }
    }
}
