/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.storageanalysis

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Bundle
import android.provider.Settings
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.widget.ArrayAdapter
import android.widget.AdapterView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.Lifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import kotlinx.coroutines.launch
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity

class StorageAnalysisActivity : AppActivity() {
    private lateinit var model: StorageAnalysisViewModel
    private lateinit var storages: List<AnalysisStorage>
    private lateinit var storageSpinner: Spinner
    private lateinit var analyzeButton: MaterialButton
    private lateinit var cancelButton: MaterialButton
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var accessPanel: View
    private lateinit var allFilesAccessPanel: View
    private lateinit var tabs: MaterialButtonToggleGroup
    private lateinit var tabsScroll: View
    private lateinit var summary: TextView
    private lateinit var resultContent: LinearLayout
    private lateinit var pageScroll: ScrollView
    private lateinit var toolbar: Toolbar
    private val tabIds = IntArray(RESULT_TABS.size)
    private var selectedTab = TAB_FILES
    private var isSettingStorage = false
    private var visibleDuplicateGroupCount = INITIAL_VISIBLE_DUPLICATE_GROUPS
    private val visibleDuplicateFileCounts = HashMap<String, Int>()
    private var renderedResult: StorageScanResult? = null
    private var renderedApplications: AppStorageResult? = null
    private var treeRoot: StorageDirectory? = null
    private var treeView: StorageTreemapView? = null
    private var treePathView: TextView? = null
    private var treeUpButton: MaterialButton? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isRecoveryRedirected) return
        setContentView(R.layout.storage_analysis_activity)
        model = ViewModelProvider(this)[StorageAnalysisViewModel::class.java]
        storages = availableAnalysisStorages(this)
        bindViews()
        bindStorageSpinner()
        bindTabs()
        bindActions()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = navigateBack()
        })
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.state.collect(::render)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (isRecoveryRedirected) return
        val state = model.state.value
        render(state)
        if (state.applications?.permissionRequired == true && hasUsageAccess()) {
            model.retryApplications()
        }
    }

    override fun onDestroy() {
        if (!isRecoveryRedirected && isFinishing) model.cancel()
        super.onDestroy()
    }

    private fun bindViews() {
        toolbar = findViewById(R.id.toolbar)
        toolbar.title = getString(R.string.storage_analysis_title)
        toolbar.setNavigationIcon(R.drawable.navigate_up_icon_white_24dp)
        toolbar.setNavigationContentDescription(R.string.storage_analysis_navigate_up)
        toolbar.setNavigationOnClickListener { navigateBack() }
        storageSpinner = findViewById(R.id.storage_spinner)
        analyzeButton = findViewById(R.id.analyze_button)
        cancelButton = findViewById(R.id.cancel_button)
        progressBar = findViewById(R.id.progress_bar)
        statusText = findViewById(R.id.status_text)
        accessPanel = findViewById(R.id.usage_access_panel)
        allFilesAccessPanel = findViewById(R.id.all_files_access_panel)
        tabs = findViewById(R.id.result_tabs)
        tabsScroll = findViewById(R.id.result_tabs_scroll)
        summary = findViewById(R.id.result_summary)
        resultContent = findViewById(R.id.result_content)
        pageScroll = findViewById(R.id.page_scroll)
    }

    private fun bindStorageSpinner() {
        storageSpinner.adapter = ArrayAdapter(this,
            android.R.layout.simple_spinner_item, storages.map { it.label }).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        storageSpinner.onItemSelectedListener = SimpleItemSelectedListener { position ->
            if (!isSettingStorage) {
                val selected = storages.getOrNull(position) ?: return@SimpleItemSelectedListener
                // Spinner callbacks may be delivered after restoring a ViewModel's state during
                // rotation. Do not clear a running/result state when the same storage is selected.
                if (selected.id == model.state.value.activeStorage?.id) return@SimpleItemSelectedListener
                if (model.state.value.isRunning) model.cancel()
                renderedResult = null
                renderedApplications = null
                summary.text = ""
                resultContent.removeAllViews()
                tabsScroll.visibility = View.GONE
                statusText.text = getString(R.string.storage_analysis_choose_storage)
                model.clearResultsForStorageSelection(selected)
            }
        }
        val activeId = model.state.value.activeStorage?.id
        val initial = storages.indexOfFirst { it.id == activeId }.takeIf { it >= 0 } ?: 0
        isSettingStorage = true
        storageSpinner.setSelection(initial, false)
        isSettingStorage = false
        if (activeId == null) storages.getOrNull(initial)?.let(model::clearResultsForStorageSelection)
    }

    private fun bindTabs() {
        RESULT_TABS.forEachIndexed { index, titleRes ->
            val id = View.generateViewId()
            tabIds[index] = id
            tabs.addView(MaterialButton(this).apply {
                this.id = id
                text = getString(titleRes)
                isCheckable = true
                setOnClickListener { showTab(index) }
            })
        }
        tabs.check(tabIds[TAB_FILES])
    }

    private fun bindActions() {
        analyzeButton.setOnClickListener {
            val storage = storages.getOrNull(storageSpinner.selectedItemPosition) ?: return@setOnClickListener
            pageScroll.smoothScrollTo(0, 0)
            renderedResult = null
            renderedApplications = null
            resultContent.removeAllViews()
            model.start(storage)
        }
        cancelButton.setOnClickListener { model.cancel() }
        findViewById<MaterialButton>(R.id.usage_access_button).setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            } catch (_: RuntimeException) {
                Toast.makeText(this, R.string.storage_analysis_usage_permission_needed, Toast.LENGTH_LONG).show()
            }
        }
        findViewById<MaterialButton>(R.id.all_files_access_button).setOnClickListener {
            openSharedStorageAccessSettings()
        }
    }

    private fun render(state: StorageAnalysisState) {
        analyzeButton.isEnabled = !state.isRunning
        storageSpinner.isEnabled = !state.isRunning
        cancelButton.visibility = if (state.isRunning) View.VISIBLE else View.GONE
        progressBar.visibility = if (state.isRunning) View.VISIBLE else View.GONE
        statusText.text = when {
            state.error != null -> state.error
            state.isRunning && state.progress != null -> progressLabel(state.progress!!)
            state.result != null && !state.isRunning -> getString(R.string.storage_analysis_complete,
                state.result.filesVisited, state.result.directoriesVisited,
                Formatter.formatFileSize(this, state.result.directoryTree.size))
            state.applications?.permissionRequired == true -> getString(R.string.storage_analysis_usage_permission_needed)
            else -> getString(R.string.storage_analysis_choose_storage)
        }
        val applicationNeedsAccess = state.applications?.permissionRequired == true
        accessPanel.visibility = if (applicationNeedsAccess) View.VISIBLE else View.GONE
        allFilesAccessPanel.visibility = if (hasSharedStorageAccess(state.activeStorage)) View.GONE else View.VISIBLE
        if (state.result != null) {
            tabsScroll.visibility = View.VISIBLE
            if (renderedResult !== state.result || renderedApplications !== state.applications) {
                if (renderedResult !== state.result) {
                    visibleDuplicateGroupCount = INITIAL_VISIBLE_DUPLICATE_GROUPS
                    visibleDuplicateFileCounts.clear()
                }
                renderedResult = state.result
                renderedApplications = state.applications
                renderSummary(state.result, state.applications)
                renderCurrentTab(state.result, state.applications)
            }
        }
    }

    private fun progressLabel(progress: ScanProgress): String = when (progress.phase) {
        ScanPhase.SCANNING -> getString(R.string.storage_analysis_progress_files,
            progress.filesVisited, progress.directoriesVisited)
        ScanPhase.CHECKING_DUPLICATES -> getString(R.string.storage_analysis_progress_duplicates,
            progress.filesVisited)
        ScanPhase.SCANNING_APPLICATIONS -> getString(R.string.storage_analysis_progress_apps,
            progress.filesVisited)
    }

    private fun renderSummary(result: StorageScanResult, applications: AppStorageResult?) {
        summary.text = buildString {
            if (result.inaccessibleEntries > 0 || result.symbolicLinksSkipped > 0 || result.opaqueVaultsSkipped > 0) {
                append(getString(R.string.storage_analysis_partial, result.inaccessibleEntries,
                    result.symbolicLinksSkipped, result.opaqueVaultsSkipped))
            }
            if (result.duplicateCandidatesOmitted > 0) {
                if (isNotEmpty()) append('\n')
                append(getString(R.string.storage_analysis_duplicate_limit, result.duplicateCandidatesOmitted))
            }
            if (result.directoriesOmitted > 0) {
                if (isNotEmpty()) append('\n')
                append(getString(R.string.storage_analysis_bounded_traversal, result.directoriesOmitted))
            }
            if (applications?.apkOnlyEstimate == true) {
                if (isNotEmpty()) append('\n')
                append(getString(R.string.storage_analysis_apps_api_legacy))
            }
        }
    }

    private fun showTab(index: Int) {
        selectedTab = index
        tabs.check(tabIds[index])
        val result = model.state.value.result ?: return
        renderCurrentTab(result, model.state.value.applications)
    }

    private fun renderCurrentTab(result: StorageScanResult, applications: AppStorageResult?) {
        resultContent.removeAllViews()
        when (selectedTab) {
            TAB_FILES -> renderFiles(result.largestFiles)
            TAB_DUPLICATES -> renderDuplicates(result.duplicates)
            TAB_APPS -> renderApplications(applications)
            TAB_FOLDERS -> renderTreemap(result.directoryTree, result.directoriesOmitted)
        }
    }

    private fun renderFiles(entries: List<StorageFileEntry>) {
        if (entries.isEmpty()) return showEmpty()
        entries.forEach { entry ->
            addRow(entry.name, entry.path, entry.size, R.drawable.file_icon_white_24dp)
        }
        if (entries.size == StorageAnalysisScanner.MAX_LARGEST_FILES) addLimitHint(entries.size)
    }

    private fun renderDuplicates(groups: List<DuplicateFileGroup>) {
        resultContent.removeAllViews()
        if (groups.isEmpty()) return showEmpty()
        val shown = groups.take(visibleDuplicateGroupCount)
        shown.forEachIndexed { index, group ->
            addRow(getString(R.string.storage_analysis_duplicate_group, group.files.size,
                group.size, group.reclaimableBytes), group.hash, group.reclaimableBytes,
                R.drawable.file_icon_white_24dp)
            val visibleCount = visibleDuplicateFileCounts[group.hash] ?: INITIAL_VISIBLE_DUPLICATE_FILES
            group.files.take(visibleCount).forEach { file ->
                addIndentedPath("${index + 1}. ${file.path}")
            }
            if (visibleCount < group.files.size) {
                addMoreButton(getString(R.string.storage_analysis_more_duplicate_files,
                    group.files.size - visibleCount)) {
                    visibleDuplicateFileCounts[group.hash] = visibleCount + DUPLICATE_FILE_PAGE_SIZE
                    model.state.value.result?.let { renderDuplicates(it.duplicates) }
                }
            }
        }
        if (groups.size > shown.size) {
            addMoreButton(getString(R.string.storage_analysis_more_duplicate_groups,
                groups.size - shown.size)) {
                visibleDuplicateGroupCount += DUPLICATE_GROUP_PAGE_SIZE
                model.state.value.result?.let { renderDuplicates(it.duplicates) }
            }
        }
    }

    private fun renderApplications(result: AppStorageResult?) {
        if (result == null) return showEmpty()
        if (result.permissionRequired) {
            resultContent.addView(TextView(this).apply {
                setText(R.string.storage_analysis_usage_permission_needed)
                setPadding(8.dp(), 12.dp(), 8.dp(), 12.dp())
            })
            return
        }
        resultContent.addView(TextView(this).apply {
            setText(if (result.apkOnlyEstimate) R.string.storage_analysis_apps_api_legacy
                else R.string.storage_analysis_apps_scope)
            setPadding(8.dp(), 8.dp(), 8.dp(), 12.dp())
        })
        if (result.entries.isEmpty()) showEmpty() else result.entries.forEach { app ->
            val icon = try { packageManager.getApplicationIcon(app.packageName) }
                catch (_: android.content.pm.PackageManager.NameNotFoundException) { null }
                catch (_: RuntimeException) { null }
            addRow(app.label, app.packageName, app.bytes,
                R.drawable.file_icon_white_24dp, icon)
        }
        if (result.unavailableCount > 0) resultContent.addView(TextView(this).apply {
            text = getString(R.string.storage_analysis_app_error_count, result.unavailableCount)
            setPadding(8.dp(), 8.dp(), 8.dp(), 8.dp())
        })
        if (result.entries.size == StorageAnalysisViewModel.MAX_APPS) addLimitHint(result.entries.size)
    }

    private fun renderTreemap(root: StorageDirectory, omitted: Long) {
        if (root.size <= 0) return showEmpty()
        treeRoot = root
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        treeUpButton = MaterialButton(this).apply {
            text = getString(R.string.storage_analysis_tree_up)
            setOnClickListener { treeView?.goUp(); updateTreeHeader() }
        }
        treePathView = TextView(this).apply {
            setPadding(8.dp(), 8.dp(), 8.dp(), 8.dp())
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        }
        header.addView(treeUpButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(treePathView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        resultContent.addView(TextView(this).apply {
            setText(R.string.storage_analysis_tree_title)
            setPadding(8.dp(), 8.dp(), 8.dp(), 8.dp())
        })
        resultContent.addView(header)
        treeView = StorageTreemapView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 480.dp())
            setRoot(root)
            onDirectoryOpened = { updateTreeHeader() }
        }
        resultContent.addView(treeView)
        updateTreeHeader()
        if (omitted > 0) resultContent.addView(TextView(this).apply {
            text = getString(R.string.storage_analysis_tree_partial, omitted)
            setPadding(8.dp(), 8.dp(), 8.dp(), 8.dp())
        })
    }

    private fun updateTreeHeader() {
        val root = treeRoot ?: return
        val current = treeView?.currentDirectory ?: root
        treePathView?.text = current.path
        treeUpButton?.isEnabled = current.path != root.path
    }

    private fun addRow(
        name: String,
        details: String,
        bytes: Long,
        fallbackIcon: Int,
        customIcon: android.graphics.drawable.Drawable? = null
    ) {
        val row = LayoutInflater.from(this).inflate(R.layout.storage_analysis_result_row, resultContent, false)
        row.findViewById<TextView>(R.id.row_name).text = name
        row.findViewById<TextView>(R.id.row_details).text = "$details\n${Formatter.formatFileSize(this, bytes)} · $bytes B"
        row.findViewById<ImageView>(R.id.row_icon).apply {
            if (customIcon != null) setImageDrawable(customIcon) else setImageResource(fallbackIcon)
        }
        resultContent.addView(row)
    }

    private fun addIndentedPath(path: String) {
        resultContent.addView(TextView(this).apply {
            text = path
            setPadding(56.dp(), 4.dp(), 8.dp(), 8.dp())
            textSize = 12f
        })
    }

    private fun addLimitHint(limit: Int) {
        resultContent.addView(TextView(this).apply {
            text = getString(R.string.storage_analysis_showing_limit, limit)
            setPadding(8.dp(), 12.dp(), 8.dp(), 12.dp())
        })
    }

    private fun addMoreButton(label: String, onClick: () -> Unit) {
        resultContent.addView(MaterialButton(this).apply {
            text = label
            setOnClickListener { onClick() }
        })
    }

    private fun showEmpty() {
        resultContent.addView(TextView(this).apply {
            setText(R.string.storage_analysis_empty)
            setPadding(8.dp(), 20.dp(), 8.dp(), 20.dp())
        })
    }

    private fun hasUsageAccess(): Boolean {
        val manager = getSystemService(android.app.AppOpsManager::class.java)
        return manager.checkOpNoThrow(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
            android.os.Process.myUid(), packageName) == android.app.AppOpsManager.MODE_ALLOWED
    }

    private fun navigateBack() {
        val current = treeView?.currentDirectory
        val root = treeRoot
        if (selectedTab == TAB_FOLDERS && current != null && root != null && current.path != root.path) {
            treeView?.goUp()
            updateTreeHeader()
        } else {
            finish()
        }
    }

    private fun hasSharedStorageAccess(storage: AnalysisStorage?): Boolean {
        if (storage == null) return true
        val path = java.io.File(storage.path)
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> Environment.isExternalStorageManager(path)
            Build.VERSION.SDK_INT == Build.VERSION_CODES.Q ->
                ContextCompat.checkSelfPermission(this, android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED && Environment.isExternalStorageLegacy(path)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ->
                ContextCompat.checkSelfPermission(this, android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
            else -> true
        }
    }

    private fun openSharedStorageAccessSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.fromParts("package", packageName, null))
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        }
        try {
            startActivity(intent)
        } catch (_: RuntimeException) {
            Toast.makeText(this, R.string.storage_analysis_all_files_explanation, Toast.LENGTH_LONG).show()
        }
    }

    private fun Int.dp(): Int = (this * resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        private const val TAB_FILES = 0
        private const val TAB_DUPLICATES = 1
        private const val TAB_APPS = 2
        private const val TAB_FOLDERS = 3
        private const val INITIAL_VISIBLE_DUPLICATE_GROUPS = 20
        private const val DUPLICATE_GROUP_PAGE_SIZE = 20
        private const val INITIAL_VISIBLE_DUPLICATE_FILES = 10
        private const val DUPLICATE_FILE_PAGE_SIZE = 20
        private val RESULT_TABS = intArrayOf(R.string.storage_analysis_tab_files,
            R.string.storage_analysis_tab_duplicates, R.string.storage_analysis_tab_apps,
            R.string.storage_analysis_tab_folders)
    }
}

private class SimpleItemSelectedListener(private val onSelected: (Int) -> Unit) :
    AdapterView.OnItemSelectedListener {
    override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
        onSelected(position)
    }
    override fun onNothingSelected(parent: AdapterView<*>?) = Unit
}
