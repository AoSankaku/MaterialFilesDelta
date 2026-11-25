package me.zhanghai.android.files.cryptomator

import android.app.Dialog
import android.content.DialogInterface
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java8.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.zhanghai.android.files.R
import me.zhanghai.android.files.filelist.FileListActivity
import me.zhanghai.android.files.solidexplorer.SolidExplorerWriteSettings
import me.zhanghai.android.files.solidexplorer.SolidExplorerWritesDisabledException
import me.zhanghai.android.files.util.ParcelableArgs
import me.zhanghai.android.files.util.ParcelableParceler
import me.zhanghai.android.files.util.args
import me.zhanghai.android.files.util.putArgs

/** Creates an encrypted generation or restores one to the originating pane's ordinary directory. */
@RequiresApi(Build.VERSION_CODES.O)
class VaultBackupDialogFragment : DialogFragment() {
    private val args by args<Args>()
    private val chooseDirectory = registerForActivityResult(FileListActivity.OpenDirectoryContract()) {
        if (it != null) onDirectorySelected(it)
    }

    private lateinit var status: TextView
    private lateinit var chooseButton: Button
    private lateinit var generationButton: Button
    private lateinit var nameLayout: TextInputLayout
    private lateinit var nameInput: TextInputEditText
    private var submit: Button? = null
    private var location: Path? = null
    private var generation: VaultBackupGeneration? = null
    private var generations: List<VaultBackupGeneration> = emptyList()
    private var generationPicker: AlertDialog? = null
    private var work: Job? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val context = requireContext()
        val padding = (24 * resources.displayMetrics.density + .5f).toInt()
        val fields = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, padding / 2)
        }
        status = TextView(context).apply {
            text = getString(if (args.restore) R.string.vault_backup_restore_message else R.string.vault_backup_create_message)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(0, 0, 0, padding / 2)
        }
        fields.addView(status)
        chooseButton = MaterialButton(context).apply {
            setText(if (args.restore) R.string.vault_backup_choose_history else R.string.vault_backup_choose_destination)
            setOnClickListener { chooseDirectory.launch(location ?: args.path.parent) }
        }
        fields.addView(chooseButton)
        generationButton = MaterialButton(context).apply {
            setText(R.string.vault_backup_choose_generation)
            setOnClickListener { chooseGeneration() }
        }
        fields.addView(generationButton)
        nameLayout = TextInputLayout(context).apply { hint = getString(R.string.vault_backup_restore_name) }
        nameInput = TextInputEditText(nameLayout.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
        }
        nameLayout.addView(nameInput)
        fields.addView(nameLayout)
        val content = ScrollView(context).apply { addView(fields) }
        return MaterialAlertDialogBuilder(context)
            .setTitle(if (args.restore) R.string.vault_backup_restore else R.string.vault_backup_create)
            .setView(content)
            .setPositiveButton(if (args.restore) R.string.vault_backup_restore_action else R.string.vault_backup_create_action, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create().apply {
                setOnShowListener {
                    submit = getButton(AlertDialog.BUTTON_POSITIVE)
                    submit?.setOnClickListener { submitOperation() }
                    updateControls()
                }
            }
    }

    private fun updateControls() {
        val enabled = work?.isActive != true
        chooseButton.isEnabled = enabled
        submit?.isEnabled = enabled && if (args.restore) generation != null else location != null
        generationButton.isVisible = args.restore && generations.isNotEmpty()
        generationButton.isEnabled = enabled
        nameLayout.isVisible = args.restore && generation != null
        nameInput.isEnabled = enabled
    }

    private fun onDirectorySelected(path: Path) {
        if (work?.isActive == true) return
        location = path
        if (!args.restore) {
            status.text = getString(R.string.vault_backup_destination_selected, path.toString())
            updateControls()
            return
        }
        generation = null
        generations = emptyList()
        generationButton.setText(R.string.vault_backup_choose_generation)
        perform(R.string.vault_backup_reading_history, { VaultBackupOperations.generations(path) }) { versions ->
            generations = versions
            status.setText(if (versions.isEmpty()) R.string.vault_backup_no_generations else R.string.vault_backup_select_generation_message)
            if (versions.isNotEmpty() && isResumed) chooseGeneration()
        }
    }

    private fun chooseGeneration() {
        if (generations.isEmpty() || generationPicker?.isShowing == true) return
        val labels = generations.map {
            getString(R.string.vault_backup_generation_label, it.vaultName, it.directory.fileName.toString())
        }.toTypedArray()
        generationPicker = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.vault_backup_choose_generation)
            .setItems(labels) { _, position ->
                generation = generations[position]
                generationButton.text = labels[position]
                nameLayout.error = null
                nameInput.setText(generation?.vaultName)
                status.text = getString(R.string.vault_backup_restore_destination, args.path.toString())
                updateControls()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun submitOperation() {
        if (work?.isActive == true || !isResumed) return
        val sessions = CryptomatorSessions.get(requireActivity().application)
        if (!args.restore) {
            val directory = location ?: return
            perform(R.string.vault_backup_creating, {
                VaultBackupOperations.backup(args.path, args.solid, directory, sessions)
            }) { created ->
                status.text = getString(R.string.vault_backup_created, created.toString())
            }
            return
        }
        val version = generation ?: return
        val writeSettings = if (version.solid) SolidExplorerWriteSettings.get(requireContext()) else null
        if (writeSettings?.isAllowed == false) {
            status.setText(R.string.solid_explorer_write_required)
            return
        }
        val name = nameInput.text?.toString().orEmpty()
        try {
            VaultBackupOperations.restoreName(name, version.solid)
        } catch (_: IllegalArgumentException) {
            nameLayout.error = getString(R.string.vault_backup_invalid_name)
            return
        }
        nameLayout.error = null
        perform(R.string.vault_backup_restoring, {
            VaultBackupOperations.restore(version, args.path, name, sessions, writeSettings)
        }) { restored ->
            parentFragmentManager.setFragmentResult(RESULT_KEY, Bundle().apply {
                putParcelable(RESULT_PATH, restored as Parcelable)
                putBoolean(RESULT_SOLID, version.solid)
            })
            dismiss()
        }
    }

    private fun <T> perform(message: Int, operation: () -> T, success: (T) -> Unit) {
        status.setText(message)
        work = lifecycleScope.launch {
            try {
                val result = runInterruptible(Dispatchers.IO, operation)
                if (isAdded && dialog?.isShowing == true) success(result)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (isAdded && dialog?.isShowing == true) {
                    status.setText(when (error) {
                        is SolidExplorerWritesDisabledException -> R.string.solid_explorer_write_required
                        is VaultBackupOperations.UnsupportedLocation -> R.string.vault_backup_location_unsupported
                        is VaultBackupOperations.ChangedBackup -> R.string.vault_backup_verification_failed
                        is VaultBackupOperations.TargetExists -> R.string.vault_backup_name_exists
                        is VaultBackupOperations.VaultUnlocked -> R.string.vault_backup_lock_required
                        else -> R.string.vault_backup_failed
                    })
                }
            } finally {
                work = null
                if (isAdded && dialog?.isShowing == true) updateControls()
            }
        }
        updateControls()
    }

    override fun onCancel(dialog: DialogInterface) {
        work?.cancel()
        super.onCancel(dialog)
    }

    override fun onStop() {
        work?.cancel()
        generationPicker?.dismiss()
        generationPicker = null
        super.onStop()
    }

    @Parcelize
    class Args(
        val path: @WriteWith<ParcelableParceler> Path,
        val restore: Boolean,
        val solid: Boolean
    ) : ParcelableArgs

    companion object {
        const val RESULT_KEY = "vault.backup.restored"
        const val RESULT_PATH = "path"
        const val RESULT_SOLID = "solid"
        private const val TAG = "vault.backup"

        fun show(fragment: Fragment, rawRoot: Path, solid: Boolean) =
            show(fragment, Args(rawRoot, restore = false, solid = solid))

        fun showRestore(fragment: Fragment, directory: Path) =
            show(fragment, Args(directory, restore = true, solid = false))

        private fun show(fragment: Fragment, args: Args) {
            val manager = fragment.childFragmentManager
            if (manager.isStateSaved || manager.findFragmentByTag(TAG) != null) return
            VaultBackupDialogFragment().putArgs(args).show(manager, TAG)
        }
    }
}
