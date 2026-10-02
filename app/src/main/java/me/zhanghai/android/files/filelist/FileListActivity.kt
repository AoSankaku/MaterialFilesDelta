/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContract
import androidx.appcompat.widget.ListPopupWindow
import androidx.fragment.app.commitNow
import java8.nio.file.Path
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.databinding.FilePaneDropdownItemBinding
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.util.createIntent
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.putArgs

class FileListActivity : AppActivity() {
    private var fragment: FileListFragment? = null
    private var panes = FilePaneNavigation()
    private val paneStates = mutableMapOf<Long, FilePaneDescriptor>()
    // Cache-only snapshots stay authoritative during a live session, even when cache I/O fails.
    private val fileListStates = mutableMapOf<Long, FileListSavedState>()
    private var panePopup: ListPopupWindow? = null
    private lateinit var paneStateStore: FilePaneStateStore
    private lateinit var paneSessionId: String

    override fun onCreate(savedInstanceState: Bundle?) {
        // The Bundle only carries this small key. The ordered pane descriptors and each pane's
        // browsing snapshot live in AtomicFiles so an unbounded pane list cannot exceed Binder's
        // activity-state transaction limit.
        val savedSessionId = savedInstanceState?.getString(STATE_PANE_SESSION_ID)
            ?.takeIf(FilePaneStateStore::isValidSessionId)
        paneSessionId = savedSessionId ?: FilePaneStateStore.newSessionId()
        paneStateStore = FilePaneStateStore(this)
        paneStateStore.pruneExpiredSessions(paneSessionId)
        val savedSession = savedSessionId?.let(paneStateStore::readSession)

        super.onCreate(savedInstanceState)

        // Calls ensureSubDecor().
        findViewById<View>(android.R.id.content)
        savedSession?.let {
            it.panes.forEach { pane -> paneStates[pane.id] = pane }
            panes = FilePaneNavigation(it.panes.map { pane -> pane.id }, it.selectedId, it.nextId)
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
        } else if (restoredPaneId != null && restoredPaneId != panes.selectedId) {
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
        if (fragment == null) {
            displayPane(null, 0)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        saveCurrentPane()
        paneStateStore.writeSession(
            paneSessionId,
            FilePaneSession(panes.ids.map { paneStates.getValue(it) }, panes.selectedId, panes.nextId)
        )
        outState.putString(STATE_PANE_SESSION_ID, paneSessionId)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing && !isChangingConfigurations) {
            paneStateStore.deleteSession(paneSessionId)
        }
    }

    override fun onStop() {
        panePopup?.dismiss()
        panePopup = null
        super.onStop()
    }

    fun onPanePathChanged(source: FileListFragment, path: Path) {
        if (source !== fragment) {
            return
        }
        paneStates.getValue(panes.selectedId).apply {
            title = path.name
            this.path = path.toUserFriendlyString()
        }
        updatePaneHeader()
    }

    fun readFileListState(source: FileListFragment): FileListSavedState? {
        val paneId = paneIdFor(source) ?: return null
        return fileListStates[paneId] ?: paneStateStore.readPaneState(paneSessionId, paneId)
            ?.also { fileListStates[paneId] = it }
    }

    fun saveFileListState(source: FileListFragment, state: FileListSavedState) {
        val paneId = paneIdFor(source) ?: return
        fileListStates[paneId] = state
        paneStateStore.writePaneState(paneSessionId, paneId, state)
    }

    private fun updatePaneHeader() {
        val pane = paneStates.getValue(panes.selectedId)
        fragment?.setPaneTitle(
            getString(R.string.file_pane_title_format, panes.selectedIndex + 1, panes.ids.size, pane.title),
            pane.path
        )
    }

    fun showPaneMenu(anchor: View) {
        if (supportFragmentManager.isStateSaved || fragment?.supportsPanes != true) {
            return
        }
        panePopup?.dismiss()
        val popup = ListPopupWindow(anchor.context).apply {
            anchorView = anchor
            isModal = true
            inputMethodMode = ListPopupWindow.INPUT_METHOD_NOT_NEEDED
            width = (360 * resources.displayMetrics.density).toInt()
                .coerceAtMost(resources.displayMetrics.widthPixels -
                    (32 * resources.displayMetrics.density).toInt())
            promptPosition = ListPopupWindow.POSITION_PROMPT_ABOVE
        }
        val addView = layoutInflater.inflate(R.layout.dropdown_item, null) as TextView
        addView.text = getString(R.string.file_pane_add)
        addView.isClickable = true
        addView.isFocusable = true
        addView.setOnClickListener {
            popup.dismiss()
            addPane()
        }
        popup.setPromptView(addView)
        popup.setAdapter(PaneAdapter(panes.ids.map { paneStates.getValue(it) }, popup))
        popup.setOnItemClickListener { _, _, position, _ ->
            popup.dismiss()
            selectPane(panes.ids[position])
        }
        popup.setOnDismissListener { if (panePopup === popup) panePopup = null }
        panePopup = popup
        popup.show()
        popup.setSelection(panes.selectedIndex)
    }

    private fun addPane() {
        val current = fragment ?: return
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

    fun closePane(id: Long) {
        if (supportFragmentManager.isStateSaved) {
            return
        }
        val remaining = panes.close(id)
        if (remaining == panes) {
            return
        }
        val wasSelected = panes.selectedId == id
        paneStates.remove(id)
        fileListStates.remove(id)
        paneStateStore.deletePaneState(paneSessionId, id)
        panes = remaining
        if (wasSelected) {
            displayPane(fragment, 0)
        } else {
            updatePaneHeader()
        }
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

    private fun displayPane(previous: FileListFragment?, direction: Int) {
        val pane = paneStates.getValue(panes.selectedId)
        val next = FileListFragment().putArgs(FileListFragment.Args(pane.intent))
        next.setInitialSavedState(pane.state)
        fragment = next
        supportFragmentManager.commitNow {
            setReorderingAllowed(true)
            if (direction > 0) {
                setCustomAnimations(R.anim.file_pane_enter_from_right, R.anim.file_pane_exit_to_left)
            } else if (direction < 0) {
                setCustomAnimations(R.anim.file_pane_enter_from_left, R.anim.file_pane_exit_to_right)
            }
            previous?.let { remove(it) }
            add(android.R.id.content, next, paneTag(pane.id))
            setPrimaryNavigationFragment(next)
        }
    }

    private inner class PaneAdapter(
        private val items: List<FilePaneDescriptor>,
        private val popup: ListPopupWindow
    ) : BaseAdapter() {
        override fun getCount(): Int = items.size
        override fun getItem(position: Int): FilePaneDescriptor = items[position]
        override fun getItemId(position: Int): Long = items[position].id
        override fun hasStableIds(): Boolean = true

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val binding = convertView?.let(FilePaneDropdownItemBinding::bind)
                ?: FilePaneDropdownItemBinding.inflate(layoutInflater, parent, false)
            val pane = getItem(position)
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
                popup.dismiss()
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
