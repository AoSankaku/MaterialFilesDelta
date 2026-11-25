/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContract
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.ListPopupWindow
import androidx.fragment.app.commitNow
import androidx.activity.viewModels
import androidx.lifecycle.ViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java8.nio.file.Path
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.app.RecoveryStore
import me.zhanghai.android.files.app.StartupRecovery
import me.zhanghai.android.files.databinding.FilePaneDropdownItemBinding
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.util.createIntent
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.putArgs
import me.zhanghai.android.files.cryptomator.CryptomatorSessions
import me.zhanghai.android.files.cryptomator.VaultPaneResume
import me.zhanghai.android.files.cryptomator.cryptomatorVaultRoot
import me.zhanghai.android.files.cryptomator.physicalVaultLocation
import me.zhanghai.android.files.cryptomator.vaultResumeDirectory
import me.zhanghai.android.files.ui.FilePaneGestureLayout
import me.zhanghai.android.files.ui.paneSwipePreviewTranslation

class FileListActivity : AppActivity() {
    private var fragment: FileListFragment? = null
    private var panes = FilePaneNavigation()
    private val paneMemory by viewModels<FilePaneMemory>()
    private val paneStates get() = paneMemory.paneStates
    // Cache-only snapshots stay authoritative during a live session, even when cache I/O fails.
    private val fileListStates get() = paneMemory.fileListStates
    private var panePopup: ListPopupWindow? = null
    private var paneDialog: AlertDialog? = null
    private lateinit var paneStateStore: FilePaneStateStore
    private lateinit var paneStatePersistence: FilePaneStatePersistence
    private lateinit var paneSessionId: String
    private var usesPersistentLauncherSession = false
    private var persistedPaneLayout: FilePaneNavigation? = null
    private var isCheckingRecoveryNotice = false
    private var hasShownRecoveryNotice = false
    private val lockListener = Runnable { purgeLockedVaults() }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (StartupRecovery.shouldRecover) {
            super.onCreate(null)
            return
        }
        // The Bundle only carries this small key. The ordered pane descriptors and each pane's
        // browsing snapshot live in AtomicFiles so an unbounded pane list cannot exceed Binder's
        // activity-state transaction limit.
        val savedSessionId = savedInstanceState?.getString(STATE_PANE_SESSION_ID)
            ?.takeIf(FilePaneStateStore::isValidSessionId)
        usesPersistentLauncherSession = isLauncherIntent(intent)
        paneStateStore = FilePaneStateStore(this, usesPersistentLauncherSession)
        paneStatePersistence = FilePaneStatePersistence(paneStateStore)
        val launcherSessionId = if (savedSessionId == null && usesPersistentLauncherSession) {
            paneStateStore.readLatestSessionId()
        } else null
        paneSessionId = savedSessionId ?: launcherSessionId ?: FilePaneStateStore.newSessionId()
        paneStatePersistence.pruneExpiredSessions(paneSessionId)
        val savedSession = savedSessionId?.let(paneStateStore::readSession)
            ?: launcherSessionId?.let(paneStateStore::readSession)
        if (savedSessionId == null && launcherSessionId != null && savedSession == null) {
            paneSessionId = FilePaneStateStore.newSessionId()
        }

        super.onCreate(savedInstanceState)

        // Calls ensureSubDecor().
        findViewById<View>(android.R.id.content)
        savedSession?.let {
            it.panes.forEach { pane -> paneStates.putIfAbsent(pane.id, pane) }
            panes = FilePaneNavigation(it.panes.map { pane -> pane.id }, it.selectedId, it.nextId)
            persistedPaneLayout = panes
        }
        fragment = (supportFragmentManager.findFragmentByTag(paneTag(panes.selectedId))
            ?: supportFragmentManager.findFragmentById(android.R.id.content)) as? FileListFragment
        val restoredPaneId = fragment?.tag?.let(::paneIdFromTag)
        if (savedSession == null) {
            val id = restoredPaneId ?: 0L
            // Retain the actual Fragment arguments when the cache session is missing. This also
            // preserves document-picker actions and their original MIME/permission options.
            val restoredIntent = fragment?.originalIntent ?: Intent(intent)
            panes = FilePaneNavigation(listOf(id), id, id + 1)
            paneStates[id] = FilePaneDescriptor(id, restoredIntent)
        } else if (!usesPersistentLauncherSession && restoredPaneId != null &&
            restoredPaneId != panes.selectedId) {
            if (restoredPaneId in panes.ids) {
                panes = panes.select(restoredPaneId)
            } else {
                val restoredFragment = checkNotNull(fragment)
                paneStates[restoredPaneId] = FilePaneDescriptor(
                    restoredPaneId, restoredFragment.originalIntent
                )
                panes = FilePaneNavigation(
                    panes.ids + restoredPaneId, restoredPaneId,
                    maxOf(panes.nextId, restoredPaneId + 1)
                )
            }
        }
        paneStates.putIfAbsent(
            panes.selectedId,
            FilePaneDescriptor(panes.selectedId, fragment?.originalIntent ?: Intent(intent))
        )
        // A restored Android task can contain a fragment from an older snapshot. The launcher
        // session is updated on pane changes, including changes made after that snapshot.
        if (fragment == null || usesPersistentLauncherSession && restoredPaneId != panes.selectedId) {
            displayPane(fragment, 0)
        }
        persistChangedLauncherPaneLayout()
        CryptomatorSessions.forApplication(application).addLockListener(lockListener)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (!this::paneStateStore.isInitialized) {
            super.onSaveInstanceState(outState)
            return
        }
        saveCurrentPane()
        persistPaneSession()
        outState.putString(STATE_PANE_SESSION_ID, paneSessionId)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        if (!this::paneStateStore.isInitialized) {
            super.onDestroy()
            return
        }
        CryptomatorSessions.forApplication(application).removeLockListener(lockListener)
        super.onDestroy()
        if (isFinishing && !isChangingConfigurations && !usesPersistentLauncherSession) {
            paneStatePersistence.deleteSession(paneSessionId)
        }
    }

    override fun onStop() {
        if (!this::paneStateStore.isInitialized) {
            super.onStop()
            return
        }
        panePopup?.dismiss()
        panePopup = null
        paneDialog?.dismiss()
        paneDialog = null
        saveCurrentPane()
        persistPaneSession()
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        if (!this::paneStateStore.isInitialized) return
        purgeLockedVaults()
    }

    override fun onPostResume() {
        super.onPostResume()
        showRecoveryNotice()
    }

    internal fun showRecoveryNotice() {
        if (!this::paneStateStore.isInitialized) return
        if (isCheckingRecoveryNotice || hasShownRecoveryNotice ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        isCheckingRecoveryNotice = true
        lifecycleScope.launch {
            val store = RecoveryStore(applicationContext)
            var recovered = false
            var shown = false
            try {
                withContext(Dispatchers.IO) { recovered = store.takeRepairNotice() }
                if (!recovered || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                    isFinishing || isDestroyed) return@launch
                MaterialAlertDialogBuilder(this@FileListActivity)
                    .setTitle(R.string.recovery_notice_title)
                    .setMessage(R.string.recovery_notice_message)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
                shown = true
                hasShownRecoveryNotice = true
            } finally {
                isCheckingRecoveryNotice = false
                if (recovered && !shown) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        store.recordRepair("deferred_notice")
                    }
                }
            }
        }
    }

    private fun purgeLockedVaults() {
        FileListViewModel.clearLockedVaultPasteState()
        fileListStates.entries.toList().forEach { (id, state) ->
            val lockedState = state.afterVaultLock() ?: return@forEach
            val path = lockedState.trailData.currentPath
            fileListStates[id] = lockedState
            paneStates[id] = FilePaneDescriptor(id, createViewIntent(path), path.name, path.toUserFriendlyString())
            paneStatePersistence.writePaneState(paneSessionId, id, lockedState)
        }
        fragment?.resetLockedVault()
    }

    fun onPanePathChanged(source: FileListFragment, path: Path) {
        if (source !== fragment) {
            return
        }
        paneStates.getValue(panes.selectedId).apply {
            title = source.paneDisplayTitle
            this.path = source.paneDisplayPath
        }
        updatePaneHeader()
    }

    suspend fun readFileListState(source: FileListFragment): FileListSavedState? {
        val paneId = paneIdFor(source) ?: return null
        fileListStates[paneId]?.let { return it }
        val state = paneStatePersistence.readPaneState(paneSessionId, paneId) ?: return null
        // The pane may have closed or a newer in-memory state may have arrived during I/O.
        if (paneId !in panes.ids || paneIdFor(source) != paneId) return null
        return fileListStates.getOrPut(paneId) { state }
    }

    fun saveFileListState(source: FileListFragment, state: FileListSavedState) {
        val paneId = paneIdFor(source) ?: return
        if (paneId !in panes.ids) return
        fileListStates[paneId] = state
        paneStatePersistence.writePaneState(paneSessionId, paneId, state)
    }

    internal fun checkpointPaneLocation(source: FileListFragment, snapshot: () -> FileListSavedState) {
        if (usesPersistentLauncherSession && source === fragment) saveFileListState(source, snapshot())
    }

    internal fun checkpointVaultDirectory(source: FileListFragment, directory: Path, state: FileListSavedState) {
        val paneId = paneIdFor(source) ?: return
        if (paneId !in panes.ids) return
        val encrypted = VaultPaneResume(paneSessionId, paneId).seal(directory) ?: return
        // Encrypt while the mount is still open; the background queue receives ciphertext only.
        paneStatePersistence.writeVaultResume(paneSessionId, paneId, encrypted)
        paneStatePersistence.writePaneState(paneSessionId, paneId, state)
        if (usesPersistentLauncherSession && persistedPaneLayout != panes) {
            fileListStates[paneId] = state
            persistPaneSession()
        }
    }

    internal suspend fun readVaultReopen(
        source: FileListFragment, mountedRoot: Path, pending: VaultReopenLocation?
    ): VaultReopenLocation? {
        val paneId = paneIdFor(source) ?: return null
        val codec = VaultPaneResume(paneSessionId, paneId)
        val encrypted = if (pending == null) paneStatePersistence.readVaultResume(paneSessionId, paneId) else null
        return withContext(Dispatchers.IO) {
            if (pending != null) pending.decrypted(mountedRoot, codec)
            else encrypted?.let { codec.open(mountedRoot, it) }
                ?.let { VaultReopenLocation.fromLayer(mountedRoot.cryptomatorVaultRoot, it) }
        }
    }

    internal fun discardFileListState(source: FileListFragment) {
        val paneId = paneIdFor(source) ?: return
        fileListStates.remove(paneId)
        paneStatePersistence.quarantinePaneState(paneSessionId, paneId)
    }

    private fun updatePaneHeader() {
        val pane = paneStates.getValue(panes.selectedId)
        fragment?.setPaneTitle(
            getString(R.string.file_pane_title_format, panes.selectedIndex + 1, pane.title),
            pane.path
        )
    }

    fun showPaneMenu(anchor: View) {
        if (supportFragmentManager.isStateSaved || fragment?.supportsPanes != true) {
            return
        }
        panePopup?.dismiss()
        paneDialog?.dismiss()
        if (window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0) {
            showSecurePaneMenu(anchor.context)
            return
        }
        val popup = ListPopupWindow(anchor.context).apply {
            anchorView = anchor
            isModal = true
            inputMethodMode = ListPopupWindow.INPUT_METHOD_NOT_NEEDED
            width = (360 * resources.displayMetrics.density).toInt()
                .coerceAtMost(resources.displayMetrics.widthPixels -
                    (32 * resources.displayMetrics.density).toInt())
        }
        popup.setAdapter(PaneAdapter(panes.ids.map { paneStates.getValue(it) }, popup::dismiss))
        popup.setOnItemClickListener { _, _, position, _ ->
            popup.dismiss()
            if (position == panes.ids.size) addPane() else selectPane(panes.ids[position])
        }
        popup.setOnDismissListener { if (panePopup === popup) panePopup = null }
        panePopup = popup
        popup.show()
        popup.setSelection(panes.selectedIndex)
    }

    private fun showSecurePaneMenu(context: Context) {
        // PopupWindow has no public secure-window flag. Keep decrypted pane names in a dialog
        // whose window is protected before it is shown, including names from inactive panes.
        lateinit var shown: AlertDialog
        val adapter = PaneAdapter(panes.ids.map { paneStates.getValue(it) }) { shown.dismiss() }
        shown = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.file_pane_switch)
            .setAdapter(adapter) { _, position ->
                shown.dismiss()
                if (position == panes.ids.size) addPane() else selectPane(panes.ids[position])
            }
            .create()
        shown.window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            if (Build.VERSION.SDK_INT >= 31) setHideOverlayWindows(true)
        }
        shown.setOnDismissListener { if (paneDialog === shown) paneDialog = null }
        paneDialog = shown
        shown.show()
        shown.window?.setLayout(
            (360 * resources.displayMetrics.density).toInt().coerceAtMost(
                resources.displayMetrics.widthPixels - (32 * resources.displayMetrics.density).toInt()
            ), ViewGroup.LayoutParams.WRAP_CONTENT
        )
        shown.listView.setSelection(panes.selectedIndex)
    }

    private fun addPane() {
        val current = fragment ?: return
        if (!current.isPaneInitialized) return
        if (supportFragmentManager.isStateSaved) {
            return
        }
        saveCurrentPane()
        val previous = fragment
        panes = panes.add()
        // Start a new browsing context in the current folder.
        paneStates[panes.selectedId] =
            FilePaneDescriptor(panes.selectedId, createViewIntent(current.currentPath))
        displayPane(previous, 1)
    }

    private fun selectPane(id: Long) {
        val selected = panes.select(id)
        if (selected == panes || supportFragmentManager.isStateSaved) {
            return
        }
        saveCurrentPane()
        val previous = fragment
        val direction = selected.selectedIndex.compareTo(panes.selectedIndex)
        panes = selected
        displayPane(previous, direction)
    }

    fun movePane(offset: Int) {
        selectPane(panes.move(offset).selectedId)
    }

    /** Updates the active content child as the finger moves over the pane. */
    fun previewPaneSwipe(distanceX: Float, startTranslationX: Float = 0f) {
        val layout = fragment?.view as? FilePaneGestureLayout ?: return
        if (fragment?.supportsPanes != true) return
        val direction = if (distanceX > 0) {
            FilePaneGestureLayout.DIRECTION_PREVIOUS
        } else {
            FilePaneGestureLayout.DIRECTION_NEXT
        }
        val width = layout.width.coerceAtLeast(1)
        val canMove = panes.move(direction) != panes
        val resistance = (48 * resources.displayMetrics.density).coerceAtLeast(1f)
        val displacement = paneSwipePreviewTranslation(
            startTranslationX + distanceX, width, canMove, resistance
        )
        layout.setPaneContentTranslation(displacement)
        layout.setNewPanePreview(
            if (panes.shouldCreatePaneForSwipe(direction)) distanceX else 0f,
            getString(R.string.file_pane_add)
        )
    }

    /** Whether an existing pane is available in this physical swipe direction. */
    fun hasAdjacentPane(direction: Int): Boolean =
        fragment?.supportsPanes == true && panes.move(direction) != panes

    /** Selects an adjacent pane and finishes the drag over the distance the finger left. */
    fun finishPaneSwipe(
        direction: Int, distanceX: Float, startTranslationX: Float = 0f
    ): Boolean {
        if (fragment?.supportsPanes != true || supportFragmentManager.isStateSaved) return false
        val selected = panes.move(direction)
        if (selected == panes) {
            if (!panes.shouldCreatePaneForSwipe(direction)) return false
            val current = fragment ?: return false
            if (!current.isPaneInitialized) return false
            saveCurrentPane()
            val previous = current
            panes = panes.add()
            paneStates[panes.selectedId] =
                FilePaneDescriptor(panes.selectedId, createViewIntent(current.currentPath))
            displayPane(previous, direction, distanceX, startTranslationX)
            return true
        }
        saveCurrentPane()
        val previous = fragment
        panes = selected
        displayPane(previous, direction, distanceX, startTranslationX)
        return true
    }

    fun closePane(id: Long) {
        if (supportFragmentManager.isStateSaved) return
        val remaining = panes.close(id)
        if (remaining == panes) return
        val current = fragment
        fun pathForPane(paneId: Long): Path? {
            if (panes.selectedId == paneId && current?.isPaneInitialized == true) return current.currentPath
            return fileListStates[paneId]?.trailData?.currentPath ?: paneStates[paneId]?.intent?.extraPath
        }
        val path = pathForPane(id)
        val destination = pathForPane(remaining.selectedId)
        if (current != null && path != null) {
            current.confirmCloseVaultPane(path, destination, {
                fragment === current && id in panes.ids && !supportFragmentManager.isStateSaved
            }) { closePaneImmediately(id) }
        } else {
            closePaneImmediately(id)
        }
    }

    private fun closePaneImmediately(id: Long) {
        val remaining = panes.close(id)
        if (remaining == panes) {
            return
        }
        val wasSelected = panes.selectedId == id
        paneStates.remove(id)
        fileListStates.remove(id)
        panes = remaining
        if (wasSelected) {
            displayPane(fragment, 0)
        } else {
            updatePaneHeader()
            persistChangedLauncherPaneLayout()
        }
        paneStatePersistence.deletePaneState(paneSessionId, id)
        paneStatePersistence.deleteVaultResume(paneSessionId, id)
    }

    private fun saveCurrentPane() {
        val current = fragment ?: return
        if (current.isAdded) {
            paneStates[panes.selectedId]?.state =
                supportFragmentManager.saveFragmentInstanceState(current)
        }
    }

    private fun paneIdFor(source: FileListFragment): Long? =
        source.tag?.let(::paneIdFromTag) ?: panes.selectedId.takeIf { source === fragment }

    private fun paneIdFromTag(tag: String): Long? =
        tag.removePrefix(PANE_TAG_PREFIX).takeIf { tag.startsWith(PANE_TAG_PREFIX) }
            ?.toLongOrNull()?.takeIf { it >= 0 && it < Long.MAX_VALUE }

    private fun displayPane(
        previous: FileListFragment?, direction: Int, swipeDistanceX: Float? = null,
        swipeStartTranslationX: Float = 0f
    ) {
        val pane = paneStates.getValue(panes.selectedId)
        val next = FileListFragment().putArgs(FileListFragment.Args(pane.intent))
        next.setInitialSavedState(pane.state)
        fragment = next
        supportFragmentManager.commitNow {
            setReorderingAllowed(true)
            if (swipeDistanceX != null) {
                // The gesture already moved the old pane with the finger. The new pane only
                // travels the distance left to finish that same physical motion.
            } else if (direction > 0) {
                setCustomAnimations(R.anim.file_pane_enter_from_right, R.anim.file_pane_exit_to_left)
            } else if (direction < 0) {
                setCustomAnimations(R.anim.file_pane_enter_from_left, R.anim.file_pane_exit_to_right)
            }
            previous?.let { remove(it) }
            add(android.R.id.content, next, paneTag(pane.id))
            setPrimaryNavigationFragment(next)
        }
        swipeDistanceX?.let { distance ->
            val width = findViewById<View>(android.R.id.content).width.coerceAtLeast(1)
            val oldPaneOffset = paneSwipePreviewTranslation(
                swipeStartTranslationX + distance, width, canMove = true,
                resistancePixels = 0f
            )
            val incomingOffset = if (direction == FilePaneGestureLayout.DIRECTION_NEXT) {
                width + oldPaneOffset
            } else {
                -width + oldPaneOffset
            }
            (next.view as? FilePaneGestureLayout)?.settleIncomingPane(incomingOffset, width)
        }
        persistChangedLauncherPaneLayout()
    }

    private fun persistChangedLauncherPaneLayout() {
        if (usesPersistentLauncherSession && persistedPaneLayout != panes) persistPaneSession()
    }

    private fun persistPaneSession() {
        val descriptors = panes.ids.map { id ->
            val pane = paneStates.getValue(id)
            // Only live snapshots can contain decrypted trails. Disk snapshots are already
            // sanitized, and reading them here could race a queued pane write.
            val state = fileListStates[id]
            if (state?.containsCryptomatorState == true) {
                val current = state.trailData.currentPath
                val root = current.vaultResumeDirectory()?.physicalVaultLocation ?: current
                FilePaneDescriptor(
                    id, intent = createViewIntent(root), title = root.name,
                    path = root.toUserFriendlyString(), state = null
                )
            } else pane
        }
        paneStateStore.writeSession(
            paneSessionId, FilePaneSession(descriptors, panes.selectedId, panes.nextId)
        )
        if (usesPersistentLauncherSession) paneStateStore.writeLatestSessionId(paneSessionId)
        persistedPaneLayout = panes
    }

    private inner class PaneAdapter(
        private val items: List<FilePaneDescriptor>,
        private val dismissMenu: () -> Unit
    ) : BaseAdapter() {
        override fun getCount(): Int = items.size + 1
        override fun getItem(position: Int): FilePaneDescriptor? = items.getOrNull(position)
        override fun getItemId(position: Int): Long = items.getOrNull(position)?.id ?: Long.MAX_VALUE
        override fun hasStableIds(): Boolean = true
        override fun getViewTypeCount(): Int = 2
        override fun getItemViewType(position: Int): Int = if (position == items.size) 1 else 0

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            if (position == items.size) {
                val addView = convertView
                    ?: layoutInflater.inflate(R.layout.file_pane_add_item, parent, false)
                addView.findViewById<TextView>(R.id.titleText).text = getString(R.string.file_pane_add)
                return addView
            }
            val binding = convertView?.let(FilePaneDropdownItemBinding::bind)
                ?: FilePaneDropdownItemBinding.inflate(layoutInflater, parent, false)
            val pane = checkNotNull(getItem(position))
            binding.titleText.text = getString(R.string.file_pane_menu_title_format, position + 1, pane.title)
            binding.titleText.setTypeface(
                null, if (pane.id == panes.selectedId) Typeface.BOLD else Typeface.NORMAL
            )
            binding.pathText.text = pane.path
            binding.closeButton.isEnabled = items.size > 1
            binding.closeButton.isFocusable = false
            binding.closeButton.contentDescription = getString(
                R.string.file_pane_close_description_format, position + 1, pane.title
            )
            binding.closeButton.setOnClickListener {
                dismissMenu()
                ConfirmCloseFilePaneDialogFragment.show(pane.id, pane.title, this@FileListActivity)
            }
            return binding.root
        }
    }

    override fun onKeyShortcut(keyCode: Int, event: KeyEvent): Boolean {
        if (fragment?.onKeyShortcut(keyCode, event) == true) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    companion object {
        private const val STATE_PANE_SESSION_ID = "filePaneSessionId"

        private const val PANE_TAG_PREFIX = "filePane:"

        internal fun isLauncherIntent(intent: Intent): Boolean =
            intent.action == Intent.ACTION_MAIN &&
                (intent.hasCategory(Intent.CATEGORY_LAUNCHER) ||
                    intent.hasCategory(Intent.CATEGORY_LEANBACK_LAUNCHER))

        private fun paneTag(id: Long): String = "$PANE_TAG_PREFIX$id"
        fun createViewIntent(path: Path): Intent =
            FileListActivity::class.createIntent()
                .setAction(Intent.ACTION_VIEW)
                .apply { extraPath = path }
    }

    class OpenFileContract : ActivityResultContract<List<MimeType>, Path?>() {
        override fun createIntent(context: Context, input: List<MimeType>): Intent =
            FileListActivity::class.createIntent()
                .setAction(Intent.ACTION_OPEN_DOCUMENT)
                .setType(MimeType.ANY.value)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_MIME_TYPES, input.map { it.value }.toTypedArray())

        override fun parseResult(resultCode: Int, intent: Intent?): Path? =
            if (resultCode == RESULT_OK) intent?.extraPath else null
    }

    class CreateFileContract : ActivityResultContract<Triple<MimeType, String?, Path?>, Path?>() {
        override fun createIntent(
            context: Context,
            input: Triple<MimeType, String?, Path?>
        ): Intent =
            FileListActivity::class.createIntent()
                .setAction(Intent.ACTION_CREATE_DOCUMENT)
                .setType(input.first.value)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .apply {
                    input.second?.let { putExtra(Intent.EXTRA_TITLE, it) }
                    input.third?.let { extraPath = it }
                }

        override fun parseResult(resultCode: Int, intent: Intent?): Path? =
            if (resultCode == RESULT_OK) intent?.extraPath else null
    }

    class OpenDirectoryContract : ActivityResultContract<Path?, Path?>() {
        override fun createIntent(context: Context, input: Path?): Intent =
            FileListActivity::class.createIntent()
                .setAction(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .apply { input?.let { extraPath = it } }

        override fun parseResult(resultCode: Int, intent: Intent?): Path? =
            if (resultCode == RESULT_OK) intent?.extraPath else null
    }
}

/** Decrypted pane snapshots survive configuration changes only in process memory. */
internal class FilePaneMemory : ViewModel() {
    val paneStates = mutableMapOf<Long, FilePaneDescriptor>()
    val fileListStates = mutableMapOf<Long, FileListSavedState>()

    override fun onCleared() {
        paneStates.clear()
        fileListStates.clear()
    }
}
