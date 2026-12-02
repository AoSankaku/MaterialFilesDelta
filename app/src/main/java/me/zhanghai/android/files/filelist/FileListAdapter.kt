/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.os.Build

import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import java8.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.zhanghai.android.fastscroll.PopupTextProvider
import me.zhanghai.android.files.R
import me.zhanghai.android.files.cryptomator.isCryptomatorContentPath
import me.zhanghai.android.files.cryptomator.isCryptomatorPath
import me.zhanghai.android.files.cryptomator.isLockedCryptomatorPath
import me.zhanghai.android.files.cryptomator.isSolidExplorerExportable
import me.zhanghai.android.files.cryptomator.isSolidExplorerFolderLocation
import me.zhanghai.android.files.provider.linux.isLinuxPath
import me.zhanghai.android.files.coil.AppIconPackageName
import me.zhanghai.android.files.coil.disableCryptomatorThumbnailCaching
import me.zhanghai.android.files.compat.foregroundCompat
import me.zhanghai.android.files.compat.getDrawableCompat
import me.zhanghai.android.files.compat.isSingleLineCompat
import me.zhanghai.android.files.databinding.FileItemGridBinding
import me.zhanghai.android.files.databinding.FileItemListBinding
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.asFileSize
import me.zhanghai.android.files.file.fileSize
import me.zhanghai.android.files.file.formatShort
import me.zhanghai.android.files.file.lastModifiedInstantOrNull
import me.zhanghai.android.files.file.iconRes
import me.zhanghai.android.files.file.isApk
import me.zhanghai.android.files.file.isImage
import me.zhanghai.android.files.file.isVideo
import me.zhanghai.android.files.provider.archive.isArchivePath
import me.zhanghai.android.files.provider.common.isEncrypted
import me.zhanghai.android.files.provider.webdav.isWebDavPath
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.ui.AnimatedListAdapter
import me.zhanghai.android.files.ui.CheckableForegroundLinearLayout
import me.zhanghai.android.files.ui.CheckableItemBackground
import me.zhanghai.android.files.util.Loading
import me.zhanghai.android.files.util.getQuantityString
import me.zhanghai.android.files.util.isMaterial3Theme
import me.zhanghai.android.files.util.layoutInflater
import me.zhanghai.android.files.util.valueCompat
import java.util.Locale
import kotlin.math.abs
import kotlin.coroutines.ContinuationInterceptor

class FileListAdapter(
    private val listener: Listener,
    private val scope: CoroutineScope
) : AnimatedListAdapter<FileItem, FileListAdapter.ViewHolder>(
    CALLBACK,
    scope.coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher
        ?: Dispatchers.Main.immediate
), PopupTextProvider {
    private var isSearching = false
    private var rawFileList: List<FileItem> = emptyList()
    private var showHiddenFiles = true
    private var shouldInvalidateDirectoryContents = false
    private var latestInputGeneration = 0L
    private var onListCommitted: ((List<FileItem>) -> Unit)? = null
    var isShowingRecentFiles: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            notifyItemRangeChanged(0, itemCount)
        }

    private lateinit var _viewType: FileViewType
    var viewType: FileViewType
        get() = _viewType
        set(value) {
            _viewType = value
            // Recreate holders for the new layout, preserving recent/search result order.
            val positions = filePositionMap
            replaceSynchronously(list, true) { newList ->
                filePositionMap = if (newList.isEmpty()) emptyMap() else positions
            }
            submitLatestInput()
        }

    private lateinit var _sortOptions: FileSortOptions
    var sortOptions: FileSortOptions
        get() = _sortOptions
        set(value) {
            _sortOptions = value
            if (!isSearching) {
                clearDisplayedList()
                submitLatestInput()
            }
        }

    var pickOptions: PickOptions? = null
        set(value) {
            field = value
            notifyItemRangeChanged(0, itemCount, PAYLOAD_STATE_CHANGED)
        }

    private val selectedFiles = fileItemSetOf()

    private var filePositionMap: Map<Path, Int> = emptyMap()

    private val directoryContentsLoader = DirectoryContentsLoader(scope, useSharedCache = true) { path ->
        filePositionMap[path]?.let { notifyItemChanged(it, PAYLOAD_DIRECTORY_CONTENTS_CHANGED) }
    }.apply { setVisiblePaths(emptySet()) }
    private val attachedHolders = mutableSetOf<ViewHolder>()
    private val scrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
            directoryContentsLoader.setPaused(newState != RecyclerView.SCROLL_STATE_IDLE)
        }
    }

    private fun updateVisibleDirectories() {
        directoryContentsLoader.setVisiblePaths(
            attachedHolders.mapNotNullTo(mutableSetOf()) { it.boundDirectoryPath }
        )
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        recyclerView.addOnScrollListener(scrollListener)
        directoryContentsLoader.setPaused(recyclerView.scrollState != RecyclerView.SCROLL_STATE_IDLE)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        recyclerView.removeOnScrollListener(scrollListener)
        attachedHolders.clear()
        updateVisibleDirectories()
        super.onDetachedFromRecyclerView(recyclerView)
    }

    override fun onViewAttachedToWindow(holder: ViewHolder) {
        super.onViewAttachedToWindow(holder)
        attachedHolders.add(holder)
        updateVisibleDirectories()
    }

    override fun onViewDetachedFromWindow(holder: ViewHolder) {
        attachedHolders.remove(holder)
        updateVisibleDirectories()
        super.onViewDetachedFromWindow(holder)
    }

    override fun onViewRecycled(holder: ViewHolder) {
        attachedHolders.remove(holder)
        holder.boundDirectoryPath = null
        updateVisibleDirectories()
        super.onViewRecycled(holder)
    }

    private lateinit var _nameEllipsize: TextUtils.TruncateAt
    var nameEllipsize: TextUtils.TruncateAt
        get() = _nameEllipsize
        set(value) {
            _nameEllipsize = value
            notifyItemRangeChanged(0, itemCount, PAYLOAD_STATE_CHANGED)
        }

    fun replaceSelectedFiles(files: FileItemSet) {
        val changedFiles = fileItemSetOf()
        val iterator = selectedFiles.iterator()
        while (iterator.hasNext()) {
            val file = iterator.next()
            if (file !in files) {
                iterator.remove()
                changedFiles.add(file)
            }
        }
        for (file in files) {
            if (file !in selectedFiles) {
                selectedFiles.add(file)
                changedFiles.add(file)
            }
        }
        for (file in changedFiles) {
            val position = filePositionMap[file.path]
            position?.let { notifyItemChanged(it, PAYLOAD_STATE_CHANGED) }
        }
    }

    private fun selectFile(file: FileItem) {
        if (!isFileSelectable(file)) {
            return
        }
        val selected = file in selectedFiles
        val pickOptions = pickOptions
        if (!selected && pickOptions != null && !pickOptions.allowMultiple) {
            listener.clearSelectedFiles()
        }
        listener.selectFile(file, !selected)
    }

    private fun selectFileRange(file: FileItem) {
        val position = getDisplayedPosition(file) ?: return
        if (!isFileSelectable(getItem(position))) {
            return
        }
        if (file in selectedFiles) {
            return
        }
        val selectedPositions = selectedFiles.mapNotNull { selectedFile ->
            getDisplayedPosition(selectedFile)
        }
        val anchorPosition = selectedPositions.minWithOrNull(
            compareBy<Int>({ abs(it - position) }, { it })
        )
        val startPosition = anchorPosition?.coerceAtMost(position) ?: position
        val endPosition = anchorPosition?.coerceAtLeast(position) ?: position
        val files = fileItemSetOf()
        for (index in startPosition..endPosition) {
            val item = getItem(index)
            if (isFileSelectable(item)) {
                files.add(item)
            }
        }
        if (files.isNotEmpty()) {
            listener.selectFiles(files, true)
        }
    }

    private fun getDisplayedPosition(file: FileItem): Int? {
        val position = filePositionMap[file.path] ?: return null
        if (position !in 0 until itemCount || getItem(position).path != file.path) {
            return null
        }
        return position
    }

    fun selectAllFiles() {
        val files = fileItemSetOf()
        for (index in 0..<itemCount) {
            val file = getItem(index)
            if (isFileSelectable(file)) {
                files.add(file)
            }
        }
        listener.selectFiles(files, true)
    }

    private fun isFileSelectable(file: FileItem): Boolean {
        val pickOptions = pickOptions ?: return true
        if (file.isCryptomatorVault) return false
        return when (pickOptions.mode) {
            PickOptions.Mode.OPEN_FILE, PickOptions.Mode.CREATE_FILE ->
                !file.attributes.isDirectory &&
                    pickOptions.mimeTypes.any { it.match(file.mimeType) }
            PickOptions.Mode.OPEN_DIRECTORY -> file.attributes.isDirectory
        }
    }

    override fun clear() {
        ++latestInputGeneration
        rawFileList = emptyList()
        shouldInvalidateDirectoryContents = false
        onListCommitted = null
        clearDisplayedList()
    }

    private fun clearDisplayedList() {
        directoryContentsLoader.clear()
        filePositionMap = emptyMap()
        super.clear()
    }

    @Deprecated("", ReplaceWith("replaceListAndSearching(list, searching)"))
    override fun replace(list: List<FileItem>, clear: Boolean) {
        throw UnsupportedOperationException()
    }

    fun replaceListAndIsSearching(
        list: List<FileItem>,
        isSearching: Boolean,
        showHiddenFiles: Boolean = true,
        invalidateDirectoryContents: Boolean = false,
        onCommitted: (List<FileItem>) -> Unit = {}
    ): Job {
        val clear = this.isSearching != isSearching
        this.isSearching = isSearching
        rawFileList = list
        this.showHiddenFiles = showHiddenFiles
        shouldInvalidateDirectoryContents = invalidateDirectoryContents
        onListCommitted = onCommitted
        if (clear) clearDisplayedList()
        return submitLatestInput()
    }

    fun invalidateDirectoryContents() {
        directoryContentsLoader.clear()
        notifyItemRangeChanged(0, itemCount, PAYLOAD_DIRECTORY_CONTENTS_CHANGED)
    }

    fun refreshSort(): Job = submitLatestInput()

    fun setDirectoryContentsSharedCacheEnabled(enabled: Boolean) {
        directoryContentsLoader.setSharedCacheEnabled(enabled)
    }

    private fun submitLatestInput(): Job {
        val rawFileList = rawFileList
        val showHiddenFiles = showHiddenFiles
        val isSearching = isSearching
        val invalidateDirectoryContents = shouldInvalidateDirectoryContents
        val requestGeneration = ++latestInputGeneration
        val onCommitted = onListCommitted
        val comparator = if (!isSearching && this::_sortOptions.isInitialized) {
            sortOptions.createComparator()
        } else {
            null
        }
        var preparedList: PreparedList? = null
        return submitList(
            scope = scope,
            prepare = {
                val workerContext = currentCoroutineContext()
                val visibleFiles = if (showHiddenFiles) rawFileList else {
                    rawFileList.filter {
                        workerContext.ensureActive()
                        showHiddenFiles || !it.isHidden
                    }
                }
                val workerComparator = comparator?.let { delegate ->
                    Comparator<FileItem> { first, second ->
                        workerContext.ensureActive()
                        delegate.compare(first, second)
                    }
                }
                val sortedFiles = if (workerComparator == null) visibleFiles else {
                    visibleFiles.sortedWith(workerComparator)
                }
                val directoryPaths = mutableSetOf<Path>()
                val positions = HashMap<Path, Int>(sortedFiles.size)
                for ((index, file) in sortedFiles.withIndex()) {
                    workerContext.ensureActive()
                    if (file.attributes.isDirectory) directoryPaths.add(file.path)
                    positions[file.path] = index
                }
                PreparedList(sortedFiles, directoryPaths, positions).also { preparedList = it }
                    .files
            },
            beforeDispatch = {
                val prepared = checkNotNull(preparedList)
                if (invalidateDirectoryContents) directoryContentsLoader.clear()
                filePositionMap = prepared.positions
                directoryContentsLoader.retain(prepared.directoryPaths)
            },
            onCommitted = {
                if (requestGeneration != latestInputGeneration) return@submitList
                if (invalidateDirectoryContents && it.isNotEmpty()) {
                    notifyItemRangeChanged(0, it.size, PAYLOAD_DIRECTORY_CONTENTS_CHANGED)
                }
                if (requestGeneration == latestInputGeneration) onCommitted?.invoke(it)
                if (requestGeneration == latestInputGeneration) {
                    shouldInvalidateDirectoryContents = false
                }
            }
        )
    }

    private data class PreparedList(
        val files: List<FileItem>,
        val directoryPaths: Set<Path>,
        val positions: Map<Path, Int>
    )

    override fun getItemViewType(position: Int): Int = viewType.ordinal

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val viewType = FileViewType.entries[viewType]
        val inflater = parent.context.layoutInflater
        val holder = when (viewType) {
            FileViewType.LIST -> ViewHolder(FileItemListBinding.inflate(inflater, parent, false))
            FileViewType.GRID -> ViewHolder(FileItemGridBinding.inflate(inflater, parent, false))
        }
        return holder.apply {
            itemLayout.apply {
                val context = context
                val isMaterial3Theme = context.isMaterial3Theme
                if (viewType == FileViewType.GRID && isMaterial3Theme) {
                    foregroundCompat =
                        context.getDrawableCompat(R.drawable.file_item_grid_foreground_material3)
                }
                background = if (viewType == FileViewType.GRID && isMaterial3Theme) {
                    CheckableItemBackground.create(4f, 12f, context)
                } else {
                    CheckableItemBackground.create(0f, 0f, context)
                }
            }
            thumbnailOutlineView?.apply {
                val context = context
                if (context.isMaterial3Theme) {
                    background = context.getDrawableCompat(
                        R.drawable.file_item_grid_thumbnail_outline_material3
                    )
                }
            }
            popupMenu = PopupMenu(menuButton.context, menuButton)
                .apply { inflate(R.menu.file_item) }
            menuButton.setOnClickListener { popupMenu.show() }
        }
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        throw UnsupportedOperationException()
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int, payloads: List<Any>) {
        val file = getItem(position)
        val isDirectory = file.attributes.isDirectory
        val isWebDavPath = file.path.isWebDavPath
        holder.boundDirectoryPath = file.path.takeIf {
            isDirectory && !file.isCryptomatorVault && !isWebDavPath
        }
        if (holder in attachedHolders) updateVisibleDirectories()
        val isEnabled = isFileSelectable(file) || isDirectory
        holder.itemLayout.isEnabled = isEnabled
        holder.iconLayout.apply {
            contentDescription = file.name
            this.isEnabled = isEnabled
        }
        holder.previewLayout?.apply {
            contentDescription = file.name
            this.isEnabled = isEnabled
        }
        holder.menuButton.isEnabled = isEnabled
        val menu = holder.popupMenu.menu
        val path = file.path
        val hasPickOptions = pickOptions != null
        val isReadOnly = path.fileSystem.isReadOnly || path.isCryptomatorPath
        menu.findItem(R.id.action_cut).isVisible = !hasPickOptions && !isReadOnly
        menu.findItem(R.id.action_copy).isVisible =
            !hasPickOptions && !path.isCryptomatorContentPath
        val checked = file in selectedFiles
        holder.itemLayout.isChecked = checked
        holder.nameText.apply {
            if (isSingleLineCompat) {
                val nameEllipsize = nameEllipsize
                ellipsize = nameEllipsize
                isSelected = nameEllipsize == TextUtils.TruncateAt.MARQUEE
            }
        }
        if (payloads.isNotEmpty()) {
            if (PAYLOAD_DIRECTORY_CONTENTS_CHANGED in payloads) {
                bindDescription(holder, file)
            }
            return
        }
        bindViewHolderAnimation(holder)
        holder.itemLayout.apply {
            setOnClickListener {
                if (selectedFiles.isEmpty()) {
                    listener.openFile(file)
                } else {
                    selectFile(file)
                }
            }
            setOnLongClickListener {
                if (selectedFiles.isEmpty()) {
                    selectFile(file)
                } else if (Settings.FILE_LIST_OPEN_ON_LONG_CLICK_WHILE_SELECTING.valueCompat) {
                    listener.openFile(file)
                } else if (file in selectedFiles) {
                    // Keep an already selected item selected on long press.
                } else if (pickOptions != null && isDirectory && !isFileSelectable(file)) {
                    listener.openFile(file)
                } else if (getDisplayedPosition(file) != null) {
                    val pickOptions = pickOptions
                    if (pickOptions != null && !pickOptions.allowMultiple) {
                        selectFile(file)
                    } else {
                        selectFileRange(file)
                    }
                }
                true
            }
        }
        holder.iconLayout.setIconTapListeners(holder, file)
        holder.previewLayout?.setIconTapListeners(holder, file)
        val isSolidExplorerFolder = file.isSolidExplorerFolder
        val iconRes = when {
            file.isCryptomatorVault -> R.drawable.cryptomator_vault_icon_24dp
            isSolidExplorerFolder -> R.drawable.solid_explorer_folder_icon_24dp
            else -> file.mimeType.iconRes
        }
        holder.iconImage.apply {
            isVisible = true
            setImageResource(iconRes)
        }
        holder.directoryThumbnailImage?.apply {
            isVisible = isDirectory
            if (isDirectory) {
                setImageResource(
                    if (isSolidExplorerFolder) iconRes else R.drawable.file_directory_thumbnail
                )
            }
        }
        holder.thumbnailOutlineView?.isVisible = !isDirectory
        val supportsThumbnail = !file.isCryptomatorVault && file.supportsThumbnail
        val shouldLoadThumbnailIcon = supportsThumbnail && holder.thumbnailIconImage != null &&
            file.mimeType.isApk
        val attributes = file.attributes
        holder.thumbnailIconImage?.apply {
            dispose()
            isVisible = !isDirectory
            setImageResource(iconRes)
            if (shouldLoadThumbnailIcon) {
                load(path to attributes)
            }
        }
        holder.thumbnailImage.apply {
            dispose()
            setImageDrawable(null)
            val shouldLoadThumbnail = supportsThumbnail && !shouldLoadThumbnailIcon
            isVisible = shouldLoadThumbnail
            if (shouldLoadThumbnail) {
                load(path to attributes) {
                    disableCryptomatorThumbnailCaching(path)
                    listener { _, _ ->
                        val iconImage = holder.thumbnailIconImage ?: holder.iconImage
                        iconImage.isVisible = false
                    }
                }
            }
        }
        holder.appIconBadgeImage.apply {
            dispose()
            setImageDrawable(null)
            val appDirectoryPackageName = file.appDirectoryPackageName
            val hasAppIconBadge = appDirectoryPackageName != null
            isVisible = hasAppIconBadge
            if (hasAppIconBadge) {
                load(AppIconPackageName(appDirectoryPackageName!!))
            }
        }
        holder.badgeImage.apply {
            val badgeIconRes = if (file.attributesNoFollowLinks.isSymbolicLink) {
                if (file.isSymbolicLinkBroken) {
                    R.drawable.error_badge_icon_18dp
                } else {
                    R.drawable.symbolic_link_badge_icon_18dp
                }
            } else if (file.attributesNoFollowLinks.isEncrypted()) {
                R.drawable.encrypted_badge_icon_18dp
            } else {
                null
            }
            val hasBadge = badgeIconRes != null
            isVisible = hasBadge
            if (hasBadge) {
                setImageResource(badgeIconRes!!)
            } else {
                setImageDrawable(null)
            }
        }
        holder.nameText.text = file.name
        bindDescription(holder, file)
        val isArchivePath = path.isArchivePath
        menu.findItem(R.id.action_copy)
            .setTitle(when {
                isArchivePath -> R.string.file_item_action_extract
                path.isSolidExplorerExportable -> R.string.solid_explorer_export_action
                else -> R.string.copy
            })
            .isVisible = !path.isCryptomatorPath || path.isSolidExplorerExportable
        menu.findItem(R.id.action_delete).isVisible = !isReadOnly
        menu.findItem(R.id.action_rename).isVisible = !isShowingRecentFiles &&
            (!isReadOnly || !hasPickOptions && path.canRenameVaultEntry)
        menu.findItem(R.id.action_open).isVisible =
            !hasPickOptions && path.isCryptomatorPath && !path.isLockedCryptomatorPath
        menu.findItem(R.id.action_encrypt_folder).isVisible = !isReadOnly && isDirectory &&
            !file.isCryptomatorVault && file.canEncrypt
        menu.findItem(R.id.action_extract).isVisible = file.isArchiveFile
        menu.findItem(R.id.action_archive).isVisible = !isShowingRecentFiles && !isArchivePath
        menu.findItem(R.id.action_open_with).isVisible = !file.isCryptomatorVault
        menu.findItem(R.id.action_open_raw_vault).isVisible =
            file.isCryptomatorVault && !hasPickOptions
        menu.findItem(R.id.action_backup_vault).isVisible = Build.VERSION.SDK_INT >= 26 &&
            !hasPickOptions && !isShowingRecentFiles && path.isLinuxPath &&
            file.attributesNoFollowLinks.isDirectory &&
            (file.isCryptomatorVault || path.isSolidExplorerFolderLocation)
        menu.findItem(R.id.action_add_bookmark).isVisible = isDirectory
        listOf(R.id.action_share, R.id.action_copy_path, R.id.action_create_shortcut,
            R.id.action_properties).forEach { menu.findItem(it)?.isVisible = !path.isCryptomatorPath }
        if (path.isCryptomatorPath) {
            listOf(R.id.action_cut, R.id.action_delete, R.id.action_extract,
                R.id.action_archive, R.id.action_share, R.id.action_copy_path, R.id.action_add_bookmark,
                R.id.action_create_shortcut, R.id.action_open_with, R.id.action_properties).forEach {
                menu.findItem(it)?.isVisible = false
            }
        }
        holder.menuButton.isVisible = menu.hasVisibleItems()
        holder.popupMenu.setOnMenuItemClickListener {
            when (it.itemId) {
                R.id.action_open -> {
                    listener.openFile(file)
                    true
                }
                R.id.action_backup_vault -> {
                    listener.backUpEncryptedFolder(file)
                    true
                }
                R.id.action_open_raw_vault -> {
                    listener.openAsOrdinaryFolder(file)
                    true
                }
                R.id.action_open_with -> {
                    listener.openFileWith(file)
                    true
                }
                R.id.action_cut -> {
                    listener.cutFile(file)
                    true
                }
                R.id.action_copy -> {
                    listener.copyFile(file)
                    true
                }
                R.id.action_delete -> {
                    listener.confirmDeleteFile(file)
                    true
                }
                R.id.action_rename -> {
                    listener.showRenameFileDialog(file)
                    true
                }
                R.id.action_encrypt_folder -> {
                    listener.encryptFolder(file)
                    true
                }
                R.id.action_extract -> {
                    listener.extractFile(file)
                    true
                }
                R.id.action_archive -> {
                    listener.showCreateArchiveDialog(file)
                    true
                }
                R.id.action_share -> {
                    listener.shareFile(file)
                    true
                }
                R.id.action_copy_path -> {
                    listener.copyPath(file)
                    true
                }
                R.id.action_add_bookmark -> {
                    listener.addBookmark(file)
                    true
                }
                R.id.action_create_shortcut -> {
                    listener.createShortcut(file)
                    true
                }
                R.id.action_properties -> {
                    listener.showPropertiesDialog(file)
                    true
                }
                else -> false
            }
        }
    }

    private fun bindDescription(holder: ViewHolder, file: FileItem) {
        if (file.isCryptomatorVault) {
            holder.descriptionText.setText(R.string.cryptomator_vault)
            return
        }
        if (!file.attributes.isDirectory && holder.directoryThumbnailImage != null) {
            holder.descriptionText.text = null
            return
        }
        val context = holder.descriptionText.context
        val attributes = file.attributes
        val lastModificationTime = attributes.lastModifiedInstantOrNull?.formatShort(context)
        val separator = context.getString(R.string.file_item_description_separator)
        val description = if (attributes.isDirectory && file.path.isWebDavPath) {
            lastModificationTime ?: context.getString(R.string.unknown)
        } else if (attributes.isDirectory) {
            val state = directoryContentsLoader.load(file.path)
            val contents = state.value
            if (contents != null) {
                val size = contents.size.asFileSize().formatHumanReadable(context)
                val fileCount = context.getQuantityString(
                    R.plurals.file_list_subtitle_file_count_format,
                    contents.fileCount.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    contents.fileCount
                )
                val count = if (contents.directoryCount > 0) {
                    val directoryCount = context.getQuantityString(
                        R.plurals.file_list_subtitle_directory_count_format,
                        contents.directoryCount.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                        contents.directoryCount
                    )
                    directoryCount + context.getString(R.string.file_list_subtitle_separator) +
                        fileCount
                } else {
                    fileCount
                }
                val contentsSeparator = if (holder.directoryThumbnailImage != null) "\n" else separator
                listOfNotNull("$size$contentsSeparator$count", lastModificationTime).joinToString("\n")
            } else {
                val status = context.getString(
                    if (state is Loading) R.string.loading else R.string.unknown
                )
                listOfNotNull(status, lastModificationTime).joinToString("\n")
            }
        } else {
            listOfNotNull(lastModificationTime, attributes.fileSize.formatHumanReadable(context))
                .joinToString(separator)
        }
        holder.descriptionText.text = description
    }

    private fun View.setIconTapListeners(holder: ViewHolder, file: FileItem) {
        setOnClickListener {
            if (!holder.itemLayout.isEnabled) return@setOnClickListener
            val selectOnTap = when {
                file.attributes.isDirectory ->
                    Settings.FILE_LIST_SELECT_FOLDERS_ON_ICON_TAP.valueCompat
                file.mimeType.isImage -> Settings.FILE_LIST_SELECT_IMAGES_ON_ICON_TAP.valueCompat
                file.mimeType.isVideo -> Settings.FILE_LIST_SELECT_VIDEOS_ON_ICON_TAP.valueCompat
                else -> Settings.FILE_LIST_SELECT_OTHER_FILES_ON_ICON_TAP.valueCompat
            }
            if (selectOnTap && isFileSelectable(file)) {
                selectFile(file)
            } else {
                holder.itemLayout.performClick()
            }
        }
        setOnLongClickListener {
            holder.itemLayout.isEnabled && holder.itemLayout.performLongClick()
        }
    }

    override fun getPopupText(view: View, position: Int): CharSequence {
        val file = getItem(position)
        return when (sortOptions.by) {
            FileSortOptions.By.NAME -> file.name.take(1).uppercase(Locale.getDefault())
            FileSortOptions.By.TYPE -> file.extension.uppercase(Locale.getDefault())
            FileSortOptions.By.SIZE -> file.attributes.fileSize.formatHumanReadable(view.context)
            FileSortOptions.By.LAST_MODIFIED ->
                file.attributes.lastModifiedInstantOrNull?.formatShort(view.context)
                    ?: view.context.getString(R.string.unknown)
        }
    }

    override val isAnimationEnabled: Boolean
        get() = Settings.FILE_LIST_ANIMATION.valueCompat

    companion object {
        private val PAYLOAD_STATE_CHANGED = Any()
        private val PAYLOAD_DIRECTORY_CONTENTS_CHANGED = Any()

        private val CALLBACK = object : DiffUtil.ItemCallback<FileItem>() {
            override fun areItemsTheSame(oldItem: FileItem, newItem: FileItem): Boolean =
                oldItem.path == newItem.path

            override fun areContentsTheSame(oldItem: FileItem, newItem: FileItem): Boolean =
                oldItem == newItem
        }
    }

    class ViewHolder private constructor(
        root: View,
        val itemLayout: CheckableForegroundLinearLayout,
        val iconLayout: View,
        val previewLayout: View?,
        val iconImage: ImageView,
        val directoryThumbnailImage: ImageView?,
        val thumbnailOutlineView: View?,
        val thumbnailIconImage: ImageView?,
        val thumbnailImage: ImageView,
        val appIconBadgeImage: ImageView,
        val badgeImage: ImageView,
        val nameText: TextView,
        val descriptionText: TextView,
        val menuButton: ImageButton
    ) : RecyclerView.ViewHolder(root) {
        constructor(binding: FileItemListBinding) : this(
            binding.root,
            binding.itemLayout,
            binding.iconLayout,
            null,
            binding.iconImage,
            null,
            null,
            null,
            binding.thumbnailImage,
            binding.appIconBadgeImage,
            binding.badgeImage,
            binding.nameText,
            binding.descriptionText,
            binding.menuButton
        )

        constructor(binding: FileItemGridBinding) : this(
            binding.root,
            binding.itemLayout,
            binding.iconLayout,
            binding.previewLayout,
            binding.iconImage,
            binding.directoryThumbnailImage,
            binding.thumbnailOutlineView,
            binding.thumbnailIconImage,
            binding.thumbnailImage,
            binding.appIconBadgeImage,
            binding.badgeImage,
            binding.nameText,
            binding.descriptionText,
            binding.menuButton
        )

        lateinit var popupMenu: PopupMenu
        var boundDirectoryPath: Path? = null
    }

    interface Listener {
        fun clearSelectedFiles()
        fun selectFile(file: FileItem, selected: Boolean)
        fun selectFiles(files: FileItemSet, selected: Boolean)
        fun openFile(file: FileItem)
        fun openAsOrdinaryFolder(file: FileItem)
        fun backUpEncryptedFolder(file: FileItem)
        fun openFileWith(file: FileItem)
        fun cutFile(file: FileItem)
        fun copyFile(file: FileItem)
        fun confirmDeleteFile(file: FileItem)
        fun showRenameFileDialog(file: FileItem)
        fun encryptFolder(file: FileItem)
        fun extractFile(file: FileItem)
        fun showCreateArchiveDialog(file: FileItem)
        fun shareFile(file: FileItem)
        fun copyPath(file: FileItem)
        fun addBookmark(file: FileItem)
        fun createShortcut(file: FileItem)
        fun showPropertiesDialog(file: FileItem)
    }
}
