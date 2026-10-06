/*
 * Copyright (c) 2026 Cryptomator vault integration contributors.
 * All Rights Reserved.
 */
package me.zhanghai.android.files.cryptomator

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Arrays
import java.util.concurrent.Executors
import java8.nio.file.LinkOption
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.provider.common.readAttributes
import me.zhanghai.android.files.provider.linux.LinuxPath
import me.zhanghai.android.files.provider.linux.syscall.Syscall
import me.zhanghai.android.files.provider.linux.syscall.SyscallException
import me.zhanghai.android.files.util.extraPath
import org.deltavault.core.LocalStore

/** Secure setup screen for creating an empty vault or encrypting a local folder. */
class CryptomatorCreateActivity : AppActivity() {
    companion object {
        private const val EXTRA_CONVERT = "cryptomator.create.convert"
        private const val TREE_REQUEST = 701

        @JvmStatic
        fun createIntent(context: Context, parent: Path): Intent =
            Intent(context, CryptomatorCreateActivity::class.java).apply {
                extraPath = parent
                putExtra(EXTRA_CONVERT, false)
            }

        @JvmStatic
        fun encryptIntent(context: Context, source: Path): Intent =
            Intent(context, CryptomatorCreateActivity::class.java).apply {
                extraPath = source
                putExtra(EXTRA_CONVERT, true)
            }

        /** Accepts either the parent used for creation or the source directory used for conversion. */
        @JvmStatic
        fun isSupported(path: Path): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
            return try {
                val absolute = path.toAbsolutePath().normalize()
                // Reject unsupported mounts without querying their provider during list loading.
                LocalVaultAccess.expectedTree(absolute)
                if (!isRealLocalDirectory(absolute) || CryptomatorVault.findContainingVault(absolute) != null ||
                    CryptomatorVault.isVaultRoot(absolute)) return false
                val parent = absolute.parent ?: return false
                isRealLocalDirectory(parent) && CryptomatorVault.findContainingVault(parent) == null
            } catch (_: IOException) {
                false
            } catch (_: SecurityException) {
                false
            } catch (_: UnsupportedOperationException) {
                false
            } catch (_: RuntimeException) {
                false
            }
        }

        private fun isRealLocalDirectory(path: Path): Boolean {
            val attributes = path.readAttributes(BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (!attributes.isDirectory || attributes.isSymbolicLink) return false
            return realPath(path) == path.toAbsolutePath().normalize()
        }

        private fun realPath(path: Path): Path {
            if (path !is LinuxPath) return path.toRealPath()
            try {
                val absolute = path.toAbsolutePath() as LinuxPath
                return path.fileSystem.getPath(Syscall.realpath(absolute.toByteString()))
            } catch (e: SyscallException) {
                throw e.toFileSystemException(path.toString())
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var operation: VaultTreeTransaction.Control? = null
    private var sourcePath: Path? = null
    private var parentPath: Path? = null
    private var parentGrant: Uri? = null
    private var converting = false
    private var resumed = false
    private var busy = false
    private var formShown = false
    private var passwordInput: EditText? = null
    private var confirmationInput: EditText? = null
    private var nameInput: EditText? = null
    private var statusView: TextView? = null
    private var progressView: ProgressBar? = null
    private var submitButton: Button? = null
    private var cancelButton: Button? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(null)
        if (isRecoveryRedirected) return
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 31) window.setHideOverlayWindows(true)
        converting = intent.getBooleanExtra(EXTRA_CONVERT, false)
        val target = intent.extraPath
        if (target == null) {
            finishWithMessage(R.string.cryptomator_operation_failed)
            return
        }
        if (!isSupported(target)) {
            finishWithMessage(R.string.cryptomator_create_unsupported)
            return
        }
        if (converting) {
            sourcePath = target.toAbsolutePath().normalize()
            parentPath = sourcePath?.parent
        } else {
            parentPath = target.toAbsolutePath().normalize()
        }
        showStatus(getString(R.string.cryptomator_parent_grant_required))
        acquireParentGrant()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onStop() {
        // The picker is launched before any password is entered. Later backgrounding cancels I/O.
        operation?.cancel()
        clearPasswordInputs()
        super.onStop()
    }

    override fun onDestroy() {
        operation?.cancel()
        worker.shutdown()
        clearPasswordInputs()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        // Keep vault names, passwords, and operation state out of saved instance state.
    }

    @Deprecated("Deprecated in Android")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != TREE_REQUEST) return
        if (resultCode != RESULT_OK || data == null) {
            finish()
            return
        }
        try {
            val parent = parentPath ?: throw IOException("Missing parent folder.")
            val expected = LocalVaultAccess.expectedTree(parent)
            parentGrant = LocalVaultAccess.acceptGrant(applicationContext, expected, data)
            verifyParentGrant(parentGrant!!, parent)
            showForm()
        } catch (e: Exception) {
            finishWithMessage(R.string.cryptomator_operation_failed)
        }
    }

    private fun acquireParentGrant() {
        val parent = parentPath ?: return finish()
        try {
            val expected = LocalVaultAccess.expectedTree(parent)
            val existing = LocalVaultAccess.findGrantedTree(applicationContext, expected)
            if (existing != null) {
                verifyParentGrant(existing, parent)
                parentGrant = existing
                showForm()
                return
            }
            startActivityForResult(LocalVaultAccess.pickerIntent(expected), TREE_REQUEST)
        } catch (_: Exception) {
            finishWithMessage(R.string.cryptomator_parent_grant_required)
        }
    }

    private fun verifyParentGrant(uri: Uri, parent: Path) {
        val parentId = LocalVaultAccess.documentIdForPath(parent.toAbsolutePath().normalize().toString())
        val tree = SafDocumentTree(applicationContext.contentResolver, uri, parentId)
        try {
            tree.children(parentId) // Also requires a writable/create-capable SAF folder.
        } finally {
            tree.close()
        }
    }

    private fun showForm() {
        if (formShown || isFinishing) return
        formShown = true
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density + 0.5f).toInt()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(16))
            isSaveEnabled = false
        }
        val scroll = ScrollView(this).apply {
            isSaveEnabled = false
            addView(content)
        }
        setContentView(scroll)
        val title = TextView(this).apply {
            text = getString(if (converting) R.string.cryptomator_convert_title else R.string.cryptomator_create_title)
            textSize = 20f
            setPadding(0, 0, 0, dp(14))
        }
        content.addView(title)
        if (converting) {
            val sourceName = sourcePath?.fileName?.toString().orEmpty()
            content.addView(TextView(this).apply {
                text = sourceName
                textSize = 16f
                setPadding(0, 0, 0, dp(8))
            })
            content.addView(TextView(this).apply {
                text = getString(R.string.cryptomator_backup_explanation)
                setPadding(0, 0, 0, dp(16))
            })
        } else {
            val field = EditText(this).apply {
                hint = getString(R.string.cryptomator_vault_name_hint)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                isSaveEnabled = false
                importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            }
            nameInput = field
            content.addView(field, matchWidth())
        }
        val passwordField = passwordField(R.string.cryptomator_password_hint)
        val confirmationField = passwordField(R.string.cryptomator_confirm_password_hint)
        passwordInput = passwordField
        confirmationInput = confirmationField
        content.addView(passwordField, matchWidth())
        content.addView(confirmationField, matchWidth())
        val status = TextView(this).apply {
            setPadding(0, dp(8), 0, dp(8))
            isSaveEnabled = false
        }
        statusView = status
        content.addView(status)
        val progress = ProgressBar(this).apply {
            visibility = android.view.View.GONE
            isIndeterminate = true
        }
        progressView = progress
        content.addView(progress)
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val submit = Button(this).apply {
            text = getString(if (converting) R.string.cryptomator_convert_button else R.string.cryptomator_create_button)
            setOnClickListener { submit() }
        }
        val cancel = Button(this).apply {
            text = getString(R.string.cryptomator_operation_cancel)
            setOnClickListener { cancelOperation() }
        }
        cancelButton = cancel
        submitButton = submit
        buttons.addView(cancel, LinearLayout.LayoutParams(0, dp(48), 1f))
        buttons.addView(submit, LinearLayout.LayoutParams(0, dp(48), 1f))
        content.addView(buttons)
        statusView?.text = ""
    }

    private fun passwordField(hintResource: Int): EditText =
        EditText(this).apply {
            hint = getString(hintResource)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            transformationMethod = PasswordTransformationMethod.getInstance()
            SecureViews.secure(this)
        }

    private fun matchWidth(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)

    private fun submit() {
        if (busy) return
        val name = if (converting) null else nameInput?.text?.toString().orEmpty()
        if (!converting && name.isNullOrEmpty()) {
            showStatus(getString(R.string.cryptomator_folder_name_required))
            return
        }
        if (!converting && !isValidName(name!!)) {
            showStatus(getString(R.string.cryptomator_folder_name_required))
            return
        }
        val password = copyChars(passwordInput)
        val confirmation = copyChars(confirmationInput)
        val minimum = Character.codePointCount(password, 0, password.size)
        val matches = password.contentEquals(confirmation)
        Arrays.fill(confirmation, '\u0000')
        if (minimum < 8) {
            Arrays.fill(password, '\u0000')
            clearPasswordInputs()
            showStatus(getString(R.string.cryptomator_password_too_short))
            return
        }
        if (!matches) {
            Arrays.fill(password, '\u0000')
            clearPasswordInputs()
            showStatus(getString(R.string.cryptomator_password_mismatch))
            return
        }
        clearPasswordInputs()
        val parent = parentPath ?: run {
            Arrays.fill(password, '\u0000')
            return
        }
        val grant = parentGrant ?: run {
            Arrays.fill(password, '\u0000')
            showStatus(getString(R.string.cryptomator_parent_grant_required))
            return
        }
        val control = VaultTreeTransaction.Control { stage ->
            val resource = when (stage) {
                1 -> R.string.cryptomator_operation_encrypting
                2 -> R.string.cryptomator_operation_verifying
                else -> R.string.cryptomator_operation_preparing
            }
            main.post { if (!isDestroyed) statusView?.setText(resource) }
        }
        val passwordCleanup = AutoCloseable { Arrays.fill(password, '\u0000') }
        control.track(passwordCleanup, 2)
        operation = control
        setBusy(true)
        main.post { if (!isDestroyed) statusView?.setText(R.string.cryptomator_operation_preparing) }
        val appContext = applicationContext
        val convertPath = sourcePath
        val targetPath = parent
        worker.execute {
            try {
                val result = if (converting) {
                    val source = convertPath ?: throw IOException("Missing source folder.")
                    runConversion(appContext, grant, targetPath, source, password, control)
                } else {
                    runCreation(appContext, grant, targetPath, name!!, password, control)
                }
                main.post {
                    if (isDestroyed) {
                        operation = null
                        return@post
                    }
                    setBusy(false)
                    operation = null
                    val destination = parent.resolve(result.targetName)
                    val message = if (result.plaintextBackupName == null) {
                        getString(R.string.cryptomator_operation_success_create)
                    } else {
                        getString(R.string.cryptomator_operation_success_convert, result.plaintextBackupName)
                    }
                    Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
                    if (resumed && !isFinishing) {
                        CryptomatorVault.open(this, destination)
                        finish()
                    } else {
                        statusView?.text = message
                    }
                }
            } catch (error: Exception) {
                main.post {
                    if (isDestroyed) {
                        operation = null
                        return@post
                    }
                    setBusy(false)
                    operation = null
                    showOperationError(error)
                }
            } finally {
                control.release(passwordCleanup)
                passwordCleanup.close()
            }
        }
    }

    private fun runCreation(
        context: Context,
        grant: Uri,
        parent: Path,
        name: String,
        password: CharArray,
        control: VaultTreeTransaction.Control,
    ): VaultTreeTransaction.Result {
        val parentId = LocalVaultAccess.documentIdForPath(parent.toAbsolutePath().normalize().toString())
        val parentTree = SafDocumentTree(context.contentResolver, grant, parentId)
        control.track(parentTree)
        return VaultTreeTransaction.create(parentTree, name, password, control) { rootId ->
            SafDocumentTree(context.contentResolver, grant, rootId)
        }
    }

    private fun runConversion(
        context: Context,
        grant: Uri,
        parent: Path,
        sourcePath: Path,
        password: CharArray,
        control: VaultTreeTransaction.Control,
    ): VaultTreeTransaction.Result {
        val parentId = LocalVaultAccess.documentIdForPath(parent.toAbsolutePath().normalize().toString())
        val sourceId = LocalVaultAccess.documentIdForPath(sourcePath.toAbsolutePath().normalize().toString())
        val parentTree = SafDocumentTree(context.contentResolver, grant, parentId)
        control.track(parentTree)
        var sourceTree: SafDocumentTree? = null
        var transferred = false
        try {
            val source = parentTree.children(parentId).singleOrNull { it.id == sourceId }
                ?: throw IOException("The source folder is no longer available.")
            if (!source.directory || source.name != sourcePath.fileName.toString()) {
                throw IOException("The source folder identity changed.")
            }
            val scopedSourceTree = SafDocumentTree(context.contentResolver, grant, sourceId, false, sourcePath)
            sourceTree = scopedSourceTree
            control.track(scopedSourceTree)
            transferred = true
            return VaultTreeTransaction.encrypt(
                parentTree,
                scopedSourceTree,
                source,
                password,
                control,
                scopedTree = { rootId -> SafDocumentTree(context.contentResolver, grant, rootId) },
                backupSourceTree = { rootId, backupName ->
                    SafDocumentTree(context.contentResolver, grant, rootId, false, parent.resolve(backupName))
                },
            )
        } finally {
            if (!transferred) {
                if (sourceTree != null) {
                    control.release(sourceTree)
                    sourceTree.close()
                }
                control.release(parentTree)
                parentTree.close()
            }
        }
    }

    private fun showOperationError(error: Exception) {
        val failures = generateSequence<Throwable>(error) { it.cause }.toList()
        val recovery = failures.filterIsInstance<VaultTreeTransaction.RecoveryRequired>().firstOrNull()
        val stageFailure = failures.filterIsInstance<VaultTreeTransaction.StageFailure>().firstOrNull()
        val cancelled = failures.any { it.message == "Operation cancelled" }
        val message = when {
            recovery != null -> getString(
                R.string.cryptomator_recovery_required, recovery.backupName, recovery.targetName
            )
            stageFailure != null -> getString(R.string.cryptomator_stage_retained, stageFailure.stageName)
            cancelled -> getString(R.string.cryptomator_operation_cancelled)
            else -> getString(R.string.cryptomator_operation_failed)
        }
        showStatus(message)
    }

    private fun cancelOperation() {
        val active = operation
        if (active == null) {
            finish()
            return
        }
        val cancelled = active.cancel()
        cancelButton?.isEnabled = false
        showStatus(getString(if (cancelled) R.string.cryptomator_operation_cancelled else R.string.cryptomator_operation_preparing))
    }

    private fun setBusy(value: Boolean) {
        busy = value
        progressView?.visibility = if (value) android.view.View.VISIBLE else android.view.View.GONE
        submitButton?.isEnabled = !value
        cancelButton?.text = getString(R.string.cryptomator_operation_cancel)
        cancelButton?.isEnabled = true
    }

    private fun showStatus(message: String) {
        statusView?.text = message
        if (statusView == null) setContentView(TextView(this).apply {
            text = message
            setPadding(32, 48, 32, 32)
        })
    }

    private fun finishWithMessage(resource: Int) {
        Toast.makeText(this, resource, Toast.LENGTH_LONG).show()
        finish()
    }

    private fun clearPasswordInputs() {
        passwordInput?.text?.clear()
        confirmationInput?.text?.clear()
    }

    private fun copyChars(editText: EditText?): CharArray {
        val text = editText?.text ?: return CharArray(0)
        return CharArray(text.length) { index -> text[index] }
    }

    private fun isValidName(name: String): Boolean {
        if (name.isEmpty() || name == "." || name == ".." || name.contains('/') || name.contains('\\') ||
            name.toByteArray(StandardCharsets.UTF_8).size > 255 || name.any { it.isISOControl() } ||
            hasUnpairedSurrogate(name)) return false
        return true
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
}
