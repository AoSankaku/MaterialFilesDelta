package me.zhanghai.android.files.cryptomator

import android.os.Build
import android.view.View
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java8.nio.file.Path
import me.zhanghai.android.files.R
import me.zhanghai.android.files.provider.archive.archiveFile
import me.zhanghai.android.files.provider.archive.isArchivePath
import me.zhanghai.android.files.util.showToast

/** Handles leaving an unlocked folder without changing the behavior of in-folder navigation. */
internal class VaultExitPrompt(private val fragment: Fragment) {
    private var dialog: AlertDialog? = null

    fun proceed(
        source: Path,
        destination: Path?,
        valid: () -> Boolean,
        onLock: (CryptomatorSessions.Entry) -> Unit = {},
        navigate: () -> Unit
    ) {
        if (dialog != null) return
        val retained = mounts(destination).mapTo(HashSet()) { it.entry }
        val leaving = mounts(source).filterNot { it.entry in retained }.asReversed()
        if (leaving.isEmpty()) {
            if (valid()) navigate()
            return
        }
        val activity = fragment.requireActivity()
        val settings = VaultExitSettings(activity)
        val choices = settings.read()
        val lock = mutableListOf<CryptomatorSessions.Entry>()
        val rememberedChanges = mutableListOf<RememberedChoice>()

        fun next(index: Int) {
            if (!valid()) return
            if (index == leaving.size) {
                if (rememberedChanges.isNotEmpty()) {
                    try {
                        val latest = settings.read()
                        rememberedChanges.forEach { latest.remember(it.folder, it.action, it.forAll) }
                        settings.save(latest)
                    } catch (_: Exception) {
                        activity.showToast(R.string.vault_exit_save_failed)
                    }
                }
                lock.forEach(onLock)
                navigate()
                val sessions = CryptomatorSessions.forApplication(activity.application)
                lock.forEach(sessions::lockOnExit)
                return
            }
            val mount = leaving[index]
            if (mount.entry.revoked) {
                next(index + 1)
                return
            }
            fun apply(action: VaultExitAction) {
                if (action == VaultExitAction.LOCK) {
                    // Revoking an outer session also revokes any inner sessions.
                    lock.add(mount.entry)
                    next(leaving.size)
                } else {
                    next(index + 1)
                }
            }
            val remembered = choices.action(mount.identity)
            if (remembered != null) {
                apply(remembered)
            } else {
                show(mount) { action, remember, forAll ->
                    if (remember) {
                        val folder = mount.identity
                        choices.remember(folder, action, forAll)
                        rememberedChanges.add(RememberedChoice(folder, action, forAll))
                    }
                    apply(action)
                }
            }
        }
        next(0)
    }

    private data class RememberedChoice(
        val folder: List<String>, val action: VaultExitAction, val forAll: Boolean
    )

    fun dismiss() {
        dialog?.dismiss()
        dialog = null
    }

    private fun show(mount: Mount, selected: (VaultExitAction, Boolean, Boolean) -> Unit) {
        val builder = MaterialAlertDialogBuilder(fragment.requireContext())
        val context = builder.context
        val density = context.resources.displayMetrics.density
        val padding = (24 * density).toInt()
        val remember = CheckBox(context).apply { setText(R.string.vault_exit_remember) }
        val onlyThis = RadioButton(context).apply {
            id = View.generateViewId()
            setText(R.string.vault_exit_this_folder)
        }
        val all = RadioButton(context).apply {
            id = View.generateViewId()
            setText(R.string.vault_exit_all_folders)
        }
        val scope = RadioGroup(context).apply {
            orientation = RadioGroup.VERTICAL
            addView(onlyThis)
            addView(all)
            check(onlyThis.id)
            isVisible = false
        }
        remember.setOnCheckedChangeListener { _, checked -> scope.isVisible = checked }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, 0, padding, 0)
            addView(remember)
            addView(scope)
        }
        val name = mount.root.fileName?.toString()
        val shown = builder.setTitle(R.string.vault_exit_title)
            .setMessage(if (name == null) context.getString(R.string.vault_exit_message)
                else context.getString(R.string.vault_exit_named, name))
            .setView(content)
            .setNeutralButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.vault_exit_lock, null)
            .setNegativeButton(R.string.vault_exit_keep, null)
            .create()
        shown.window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            if (Build.VERSION.SDK_INT >= 31) setHideOverlayWindows(true)
        }
        val sessions = CryptomatorSessions.forApplication(fragment.requireActivity().application)
        val onLocked = Runnable {
            if (mount.entry.revoked && dialog === shown) dismiss()
        }
        shown.setOnDismissListener {
            sessions.removeLockListener(onLocked)
            if (dialog === shown) dialog = null
        }
        shown.setOnShowListener {
            val iconSize = (18 * density + .5f).toInt()
            for ((which, iconRes) in listOf(
                AlertDialog.BUTTON_POSITIVE to R.drawable.lock_icon_white_24dp,
                AlertDialog.BUTTON_NEGATIVE to R.drawable.lock_open_icon_white_24dp,
                AlertDialog.BUTTON_NEUTRAL to R.drawable.close_icon_white_24dp
            )) {
                val button = shown.getButton(which)
                val icon = AppCompatResources.getDrawable(button.context, iconRes)?.mutate() ?: continue
                icon.setTintList(button.textColors)
                icon.setBounds(0, 0, iconSize, iconSize)
                button.compoundDrawablePadding = (6 * density + .5f).toInt()
                button.setCompoundDrawablesRelative(icon, null, null, null)
            }
            for ((button, action) in listOf(
                AlertDialog.BUTTON_POSITIVE to VaultExitAction.LOCK,
                AlertDialog.BUTTON_NEGATIVE to VaultExitAction.KEEP_UNLOCKED
            )) {
                shown.getButton(button).setOnClickListener {
                    val save = remember.isChecked
                    val forAll = scope.checkedRadioButtonId == all.id
                    dismiss()
                    selected(action, save, forAll)
                }
            }
        }
        dialog = shown
        sessions.addLockListener(onLocked)
        shown.show()
    }

    private class Mount(val entry: CryptomatorSessions.Entry, val root: Path) {
        val identity: List<String>
            get() {
                val components = mutableListOf<String>()
                var path = root
                while (path.isCryptomatorPath) {
                    components.add(path.toAbsolutePath().normalize().toString())
                    path = path.cryptomatorVaultRoot
                }
                val outer = generateSequence(entry) { it.parent }.last()
                return listOf(outer.backupKey) + components.asReversed()
            }
    }

    private fun mounts(path: Path?): List<Mount> {
        val result = mutableListOf<Mount>()
        var current = path ?: return result
        while (current.isArchivePath) current = current.archiveFile
        while (current.isCryptomatorPath) {
            val entry = mountedVaultEntry(current) ?: break
            val root = current.cryptomatorVaultRoot
            if (!entry.revoked) result.add(Mount(entry, root))
            current = root
        }
        return result
    }
}
