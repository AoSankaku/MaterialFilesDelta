/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.cryptomator

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import java.nio.CharBuffer
import java8.nio.file.Path
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.cryptomator.VaultTextEditorViewModel.Message
import me.zhanghai.android.files.cryptomator.VaultTextEditorViewModel.Phase
import me.zhanghai.android.files.cryptomator.VaultTextEditorViewModel.State
import me.zhanghai.android.files.databinding.TextEditorFragmentBinding
import me.zhanghai.android.files.filelist.name
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.viewer.text.createConfirmCloseDialog

/** Full-screen editor for unlocked, mounted Cryptomator files. */
class VaultTextEditorActivity : AppActivity() {
    private lateinit var binding: TextEditorFragmentBinding
    private lateinit var editorViewModel: VaultTextEditorViewModel
    private lateinit var vaultPath: Path
    private var saveItem: MenuItem? = null
    private var closePrompt: androidx.appcompat.app.AlertDialog? = null
    private var isInstallingText = false
    private var hasInstalledText = false
    private var handledMessageId = 0
    private var currentPhase = Phase.LOADING

    private val lockListener = Runnable {
        if (::vaultPath.isInitialized && vaultPath.isLockedCryptomatorPath) onVaultLocked()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isRecoveryRedirected) return

        val path = intent.extraPath
        if (path == null || !path.isCryptomatorPath || path.isLockedCryptomatorPath) {
            finish()
            return
        }
        vaultPath = path
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 31) window.setHideOverlayWindows(true)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        editorViewModel = ViewModelProvider(
            this,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    require(modelClass.isAssignableFrom(VaultTextEditorViewModel::class.java))
                    return VaultTextEditorViewModel(
                        path, CryptomatorSessions.forApplication(application)
                    ) as T
                }
            }
        )[VaultTextEditorViewModel::class.java]
        CryptomatorSessions.forApplication(application).addLockListener(lockListener)

        binding = TextEditorFragmentBinding.inflate(layoutInflater)
        // Never let Android serialize the editor view hierarchy into a saved-state Bundle.
        binding.root.isSaveFromParentEnabled = false
        binding.textEdit.isSaveEnabled = false
        binding.textEdit.blocksClipboardActions = true
        binding.textEdit.inputType = binding.textEdit.inputType or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        SecureViews.secure(binding.textEdit)
        if (!editorViewModel.state.value.writable) {
            binding.textEdit.keyListener = null
            binding.textEdit.isFocusable = false
            binding.textEdit.isFocusableInTouchMode = false
            binding.textEdit.isCursorVisible = false
            binding.textEdit.clearFocus()
        }
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.apply {
            title = path.name
            setDisplayHomeAsUpEnabled(true)
            setDisplayShowHomeEnabled(true)
        }

        binding.textEdit.doAfterTextChanged {
            if (!isInstallingText) it?.let(editorViewModel::updateDirty)
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = requestClose()
        })
        lifecycleScope.launch {
            editorViewModel.state.collect(::render)
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        saveItem = menu.add(Menu.NONE, R.id.action_save, Menu.NONE, getString(R.string.save)).apply {
            setIcon(R.drawable.save_icon_control_normal_24dp)
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setContentDescription(getString(R.string.save))
        }
        updateSaveAction()
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        updateSaveAction()
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        R.id.action_save -> {
            save()
            true
        }
        else -> super.onOptionsItemSelected(item)
    }

    override fun onSupportNavigateUp(): Boolean {
        requestClose()
        return true
    }

    override fun onDestroy() {
        closePrompt?.dismiss()
        closePrompt = null
        if (isChangingConfigurations && hasInstalledText && ::editorViewModel.isInitialized &&
            currentPhase != Phase.LOCKED && ::binding.isInitialized
        ) {
            binding.textEdit.text?.let { text ->
                editorViewModel.retainEditorDraft(
                    text,
                    binding.textEdit.selectionStart.coerceAtLeast(0),
                    binding.textEdit.selectionEnd.coerceAtLeast(0)
                )
            }
        }
        if (::binding.isInitialized) wipeEditor()
        if (::vaultPath.isInitialized) {
            CryptomatorSessions.forApplication(application).removeLockListener(lockListener)
        }
        super.onDestroy()
    }

    private fun render(state: State) {
        if (state.phase == Phase.LOCKED) {
            onVaultLocked()
            return
        }
        currentPhase = state.phase
        val loading = state.phase == Phase.LOADING
        val saving = state.phase == Phase.SAVING
        binding.progress.visibility = if (loading || saving) View.VISIBLE else View.GONE
        when (state.phase) {
            Phase.LOADING -> {
                binding.textEdit.visibility = View.GONE
                binding.errorText.clear()
            }
            Phase.READY, Phase.SAVING -> {
                binding.textEdit.visibility = View.VISIBLE
                binding.errorText.clear()
                if (!hasInstalledText) installEditorText()
                binding.textEdit.isEnabled = !saving
            }
            Phase.LOAD_FAILED -> {
                binding.textEdit.visibility = View.GONE
                binding.errorText.showMessage(
                    R.string.user_error_title_text, R.string.cryptomator_preview_failed
                )
            }
            Phase.TOO_LARGE -> {
                binding.textEdit.visibility = View.GONE
                binding.errorText.showMessage(
                    R.string.user_error_title_text, R.string.cryptomator_text_too_large
                )
            }
            Phase.LOCKED -> return
        }
        supportActionBar?.title = getString(
            if (state.dirty) R.string.text_editor_title_changed_format else R.string.text_editor_title_format,
            vaultPath.name
        )
        updateSaveAction()
        showMessage(state)
    }

    private fun installEditorText() {
        val draft = editorViewModel.takeEditorDraft() ?: return
        hasInstalledText = true
        isInstallingText = true
        try {
            binding.textEdit.setText(CharBuffer.wrap(draft.text))
            binding.textEdit.setSelection(
                draft.selectionStart.coerceIn(0, binding.textEdit.length()),
                draft.selectionEnd.coerceIn(0, binding.textEdit.length())
            )
        } finally {
            draft.text.fill('\u0000')
            isInstallingText = false
        }
        if (editorViewModel.state.value.writable) binding.textEdit.requestFocus()
    }

    private fun showMessage(state: State) {
        if (state.message == null || state.messageId == handledMessageId) return
        handledMessageId = state.messageId
        editorViewModel.acknowledgeMessage(state.messageId)
        when (state.message) {
            Message.SAVED, Message.SAVED_AND_CLOSE -> {
                showToast(R.string.text_editor_save_success)
                val text = binding.textEdit.text ?: ""
                if (state.message == Message.SAVED_AND_CLOSE && !editorViewModel.isDirty(text)) {
                    finish()
                } else {
                    editorViewModel.updateDirty(text)
                }
            }
            Message.SAVE_FAILED -> showToast(R.string.cryptomator_operation_failed)
            Message.TOO_LARGE -> showToast(R.string.cryptomator_text_too_large)
        }
    }

    private fun save(closeAfterSave: Boolean = false) {
        val state = editorViewModel.state.value
        val text = binding.textEdit.text ?: return
        if (state.phase != Phase.READY || !state.writable || !editorViewModel.isDirty(text)) return
        binding.textEdit.isEnabled = false
        editorViewModel.save(text, closeAfterSave)
    }

    private fun updateSaveAction() {
        val state = if (::editorViewModel.isInitialized) editorViewModel.state.value else null
        saveItem?.isEnabled = state?.phase == Phase.READY && state.writable && state.dirty
    }

    private fun requestClose() {
        if (!::editorViewModel.isInitialized || currentPhase == Phase.SAVING ||
            editorViewModel.state.value.phase == Phase.SAVING ||
            editorViewModel.state.value.phase == Phase.LOCKED
        ) return
        if (!editorViewModel.isDirty(binding.textEdit.text ?: "")) {
            finish()
            return
        }
        if (closePrompt?.isShowing == true) return
        closePrompt = createConfirmCloseDialog(
            this, onSaveAndClose = { save(closeAfterSave = true) }, onDiscard = ::finish
        ).also { dialog ->
            dialog.setOnDismissListener { closePrompt = null }
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            if (Build.VERSION.SDK_INT >= 31) dialog.window?.setHideOverlayWindows(true)
            dialog.show()
        }
    }

    private fun onVaultLocked() {
        if (!::binding.isInitialized || currentPhase == Phase.LOCKED) {
            if (::editorViewModel.isInitialized) editorViewModel.lock()
            finish()
            return
        }
        currentPhase = Phase.LOCKED
        editorViewModel.lock()
        closePrompt?.dismiss()
        closePrompt = null
        binding.progress.visibility = View.GONE
        binding.errorText.clear()
        binding.textEdit.isEnabled = false
        binding.textEdit.visibility = View.GONE
        binding.toolbar.title = ""
        intent.extraPath = null
        wipeEditor()
        finish()
    }

    private fun wipeEditor() {
        if (!::binding.isInitialized) return
        isInstallingText = true
        binding.textEdit.text?.clear()
        isInstallingText = false
    }

    companion object {
        fun createIntent(context: Context, path: Path): Intent =
            Intent(context, VaultTextEditorActivity::class.java).apply { extraPath = path }
    }
}
