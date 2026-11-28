package me.zhanghai.android.files.cryptomator

import android.app.Dialog
import android.content.DialogInterface
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.text.InputType
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.UUID
import java8.nio.file.LinkOption
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.zhanghai.android.files.R
import me.zhanghai.android.files.provider.common.FileChangeNotifications
import me.zhanghai.android.files.provider.common.readAttributes
import me.zhanghai.android.files.provider.linux.LinuxPath
import me.zhanghai.android.files.solidexplorer.SolidExplorerFolder
import me.zhanghai.android.files.solidexplorer.SolidExplorerWriteSettings
import me.zhanghai.android.files.solidexplorer.SolidExplorerWritesDisabledException
import me.zhanghai.android.files.util.ParcelableArgs
import me.zhanghai.android.files.util.ParcelableParceler
import me.zhanghai.android.files.util.args
import me.zhanghai.android.files.util.putArgs
import org.deltavault.core.LocalStore

/** Creates an empty .sec folder without exposing a partially created final entry. */
@RequiresApi(Build.VERSION_CODES.O)
class SolidExplorerCreateDialogFragment : DialogFragment() {
    private val args by args<Args>()
    private lateinit var nameLayout: TextInputLayout
    private lateinit var nameInput: TextInputEditText
    private lateinit var passwordLayout: TextInputLayout
    private lateinit var passwordInput: TextInputEditText
    private lateinit var confirmationLayout: TextInputLayout
    private lateinit var confirmationInput: TextInputEditText
    private lateinit var status: TextView
    private var submitButton: Button? = null
    private var operation: Job? = null
    private var operationPassword: CharArray? = null
    private var isWorking = false

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val context = requireContext()
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (24 * resources.displayMetrics.density + 0.5f).toInt()
            setPadding(padding, padding / 2, padding, padding / 2)
            isSaveEnabled = false
        }
        status = TextView(context).apply {
            text = getString(R.string.solid_explorer_create_message)
            isSaveEnabled = false
            setPadding(0, 0, 0, (12 * resources.displayMetrics.density + 0.5f).toInt())
        }
        content.addView(status)

        nameLayout = TextInputLayout(context).apply {
            hint = getString(R.string.solid_explorer_create_name)
            isSaveEnabled = false
        }
        nameInput = TextInputEditText(nameLayout.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_NEXT
            isSaveEnabled = false
        }
        nameLayout.addView(nameInput)
        content.addView(nameLayout)

        passwordLayout = TextInputLayout(context).apply {
            hint = getString(R.string.solid_explorer_create_password)
            endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
            errorIconDrawable = null
            isSaveEnabled = false
        }
        passwordInput = TextInputEditText(passwordLayout.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_NEXT
            SecureViews.secure(this)
        }
        passwordLayout.addView(passwordInput)
        content.addView(passwordLayout)

        confirmationLayout = TextInputLayout(context).apply {
            hint = getString(R.string.solid_explorer_create_confirm_password)
            endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
            errorIconDrawable = null
            isSaveEnabled = false
        }
        confirmationInput = TextInputEditText(confirmationLayout.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_DONE
            SecureViews.secure(this)
            setOnEditorActionListener { _, action, _ ->
                if (action != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
                submit()
                true
            }
        }
        confirmationLayout.addView(confirmationInput)
        content.addView(confirmationLayout)

        return MaterialAlertDialogBuilder(context)
            .setTitle(R.string.solid_explorer_create_title)
            .setView(content)
            .setPositiveButton(R.string.solid_explorer_create_action, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create().apply {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                if (Build.VERSION.SDK_INT >= 31) window?.setHideOverlayWindows(true)
                setOnShowListener {
                    submitButton = getButton(AlertDialog.BUTTON_POSITIVE)
                    submitButton?.setOnClickListener { submit() }
                    getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                        if (isWorking) cancelOperation()
                        dismiss()
                    }
                    updateControls()
                    nameInput.requestFocus()
                }
            }
    }

    private fun submit() {
        if (isWorking || !isResumed) return
        val writeSettings = SolidExplorerWriteSettings.get(requireContext())
        if (!writeSettings.isAllowed) {
            clearPasswordInputs()
            status.setText(R.string.solid_explorer_write_required)
            return
        }
        val enteredName = nameInput.text?.toString().orEmpty()
        if (enteredName.trim().isEmpty()) {
            nameLayout.error = getString(R.string.solid_explorer_create_name_required)
            return
        }
        val finalName = try {
            finalFolderName(enteredName)
        } catch (_: InvalidNameException) {
            nameLayout.error = getString(R.string.solid_explorer_create_name_invalid)
            return
        }
        nameLayout.error = null

        val password = passwordChars(passwordInput)
        val confirmation = passwordChars(confirmationInput)
        passwordInput.text?.clear()
        confirmationInput.text?.clear()
        if (password.isEmpty()) {
            password.fill('\u0000')
            confirmation.fill('\u0000')
            passwordLayout.error = getString(R.string.solid_explorer_create_password_required)
            return
        }
        passwordLayout.error = null
        if (!password.contentEquals(confirmation)) {
            password.fill('\u0000')
            confirmation.fill('\u0000')
            confirmationLayout.error = getString(R.string.solid_explorer_create_password_mismatch)
            return
        }
        confirmation.fill('\u0000')
        confirmationLayout.error = null

        isWorking = true
        operationPassword = password
        status.setText(R.string.solid_explorer_create_working)
        updateControls()
        val parent = args.parent
        operation = lifecycleScope.launch {
            try {
                val created = runInterruptible(Dispatchers.IO) {
                    createEmptyFolder(parent, finalName, password, writeSettings)
                }
                if (!isAdded) return@launch
                FileChangeNotifications.changed(created.parent ?: parent)
                parentFragmentManager.setFragmentResult(RESULT_KEY, Bundle().apply {
                    putParcelable(RESULT_PATH, created as Parcelable)
                })
                dismiss()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (isAdded && dialog?.isShowing == true) {
                    status.setText(when (error) {
                        is SolidExplorerWritesDisabledException -> R.string.solid_explorer_write_required
                        is UnsupportedParentException -> R.string.solid_explorer_create_unsupported
                        is TargetExistsException -> R.string.solid_explorer_create_exists
                        else -> R.string.solid_explorer_create_failed
                    })
                }
            } finally {
                password.fill('\u0000')
                if (operationPassword === password) operationPassword = null
                isWorking = false
                if (isAdded && dialog?.isShowing == true) updateControls()
            }
        }
    }

    private fun updateControls() {
        val enabled = !isWorking
        nameInput.isEnabled = enabled
        passwordInput.isEnabled = enabled
        confirmationInput.isEnabled = enabled
        submitButton?.isEnabled = enabled
    }

    private fun cancelOperation() {
        operation?.cancel()
        operation = null
        operationPassword?.fill('\u0000')
        operationPassword = null
        clearPasswordInputs()
    }

    private fun clearPasswordInputs() {
        if (this::passwordInput.isInitialized) passwordInput.text?.clear()
        if (this::confirmationInput.isInitialized) confirmationInput.text?.clear()
    }

    override fun onCancel(dialog: DialogInterface) {
        cancelOperation()
        super.onCancel(dialog)
    }

    override fun onStop() {
        cancelOperation()
        super.onStop()
    }

    override fun onDestroy() {
        cancelOperation()
        super.onDestroy()
    }

    @Parcelize
    class Args(val parent: @WriteWith<ParcelableParceler> Path) : ParcelableArgs

    companion object {
        const val RESULT_KEY = "solid_explorer.create"
        const val RESULT_PATH = "path"
        private const val STAGE_PREFIX = ".solid-explorer-create-"

        fun show(fragment: Fragment, parent: Path) {
            val manager = fragment.childFragmentManager
            if (manager.isStateSaved || manager.findFragmentByTag(RESULT_KEY) != null) return
            SolidExplorerCreateDialogFragment().putArgs(Args(parent)).show(manager, RESULT_KEY)
        }

        private fun createEmptyFolder(
            parent: Path, targetName: String, password: CharArray, writeSettings: SolidExplorerWriteSettings
        ): Path {
            writeSettings.checkAllowed()
            val absoluteParent = requireSupportedParent(parent)

            val parentTree = LocalDocumentTree(absoluteParent.toString(), true)
            val parentId = parentTree.rootId()
            var stage: LocalStore.Document? = null
            var stageName: String? = null
            var published = false
            var failure: Throwable? = null
            try {
                checkNotInterrupted()
                val initial = parentTree.children(parentId)
                if (initial.any { it.name == targetName }) throw TargetExistsException()

                stageName = newStageName(parentTree, parentId)
                val previousIds = parentTree.children(parentId).mapTo(HashSet()) { it.id }
                val created = writeSettings.withWriteAccess { parentTree.create(parentId, stageName, true) }
                val observed = parentTree.children(parentId).singleOrNull { it.id == created.id }
                if (observed != null && observed.id !in previousIds &&
                    observed.name == stageName && observed.directory) {
                    stage = observed
                }
                if (created.id.isBlank() || created.id in previousIds || created.name != stageName ||
                    !created.directory || stage == null) {
                    throw IOException("The staging folder could not be verified.")
                }

                checkNotInterrupted()
                val stageTree = parentTree.scope(checkNotNull(stage).id, true)
                try {
                    SolidExplorerFolder.create(stageTree, password, writeSettings).close()
                } finally {
                    stageTree.close()
                }

                checkNotInterrupted()
                if (parentTree.children(parentId).any { it.name == targetName }) {
                    throw TargetExistsException()
                }
                val currentStage = parentTree.children(parentId).singleOrNull {
                    it.id == stage?.id && it.name == stageName && it.directory
                } ?: throw IOException("The staging folder changed during creation.")
                val renamed = writeSettings.withWriteAccess { parentTree.rename(currentStage.id, targetName) }
                if (renamed.id.isBlank() || renamed.id != currentStage.id ||
                    renamed.name != targetName || !renamed.directory) {
                    throw IOException("The encrypted folder could not be published exactly.")
                }
                val verified = parentTree.children(parentId).singleOrNull {
                    it.id == renamed.id && it.name == targetName && it.directory
                } ?: throw IOException("The published encrypted folder could not be verified.")
                if (verified.name != renamed.name) throw IOException("The published name did not match.")
                stage = null
                published = true
                return absoluteParent.resolve(targetName)
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                val ownedStage = stage
                val ownedStageName = stageName
                if (!published && ownedStage != null && ownedStageName != null) {
                    val wasInterrupted = Thread.interrupted()
                    try {
                        val current = parentTree.children(parentId).singleOrNull { it.id == ownedStage.id }
                        if (current?.name == ownedStageName && current.directory) {
                            parentTree.delete(current.id)
                        }
                    } catch (cleanupError: Exception) {
                        failure?.addSuppressed(cleanupError)
                    } finally {
                        if (wasInterrupted) Thread.currentThread().interrupt()
                    }
                }
                parentTree.close()
            }
        }

        private fun newStageName(tree: LocalStore.DocumentTree, parentId: String): String {
            repeat(8) {
                val name = STAGE_PREFIX + UUID.randomUUID()
                if (tree.children(parentId).none { it.name == name }) return name
            }
            throw IOException("Unable to allocate a staging folder.")
        }

        private fun requireSupportedParent(parent: Path): LinuxPath {
            val absolute = parent.toAbsolutePath().normalize() as? LinuxPath
                ?: throw UnsupportedParentException()
            try {
                LocalVaultAccess.documentIdForPath(absolute.toString())
                val attributes = absolute.readAttributes(
                    BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
                )
                if (!attributes.isDirectory || attributes.isSymbolicLink || absolute.isRootRequired(false) ||
                    CryptomatorVault.isVaultRoot(absolute) || CryptomatorVault.findContainingVault(absolute) != null ||
                    CryptomatorVault.resolveRealPath(absolute) != absolute) {
                    throw UnsupportedParentException()
                }
                return absolute
            } catch (error: UnsupportedParentException) {
                throw error
            } catch (_: Exception) {
                throw UnsupportedParentException()
            }
        }

        private fun finalFolderName(input: String): String {
            val name = input.trim()
            if (name.isEmpty() || name == "." || name == ".." || name.contains('/') ||
                name.contains('\\') || name.any { it.isISOControl() } || hasUnpairedSurrogate(name)) {
                throw InvalidNameException()
            }
            val finalName = if (name.endsWith(".sec")) name else "$name.sec"
            if (finalName.toByteArray(StandardCharsets.UTF_8).size > 255) throw InvalidNameException()
            return finalName
        }

        private fun hasUnpairedSurrogate(value: String): Boolean {
            var index = 0
            while (index < value.length) {
                val character = value[index]
                if (character.isHighSurrogate()) {
                    if (index + 1 == value.length || !value[index + 1].isLowSurrogate()) return true
                    index += 2
                } else {
                    if (character.isLowSurrogate()) return true
                    index++
                }
            }
            return false
        }

        private fun passwordChars(input: TextInputEditText): CharArray {
            val text = input.text ?: return CharArray(0)
            return CharArray(text.length) { text[it] }
        }

        private fun checkNotInterrupted() {
            if (Thread.currentThread().isInterrupted) throw IOException("Folder creation was cancelled.")
        }
    }
}

private class InvalidNameException : IOException()
private class UnsupportedParentException : IOException()
private class TargetExistsException : IOException()
