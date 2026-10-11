/*
 * Copyright (c) 2026 Material Files contributors.
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.os.Handler
import android.os.Looper
import androidx.annotation.MainThread
import java8.nio.file.Path
import me.zhanghai.android.files.cryptomator.isCryptomatorContentPath
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.provider.common.FileChangeNotifications
import java.util.LinkedHashMap

/** Process-local snapshots used when panes are opened without requesting a refresh. */
internal object FileListCache {
    private val lock = Any()
    private val listings = LinkedHashMap<Path, List<FileItem>>()
    private val directoryContents = LinkedHashMap<Path, DirectoryContents>()
    private val listingRevisions = mutableMapOf<Path, Long>()
    private val listingSubtreeRevisions = mutableMapOf<Path, Long>()
    private val contentsRevisions = mutableMapOf<Path, Long>()
    private val contentsSubtreeRevisions = mutableMapOf<Path, Long>()
    private val listeners = mutableSetOf<(Path, Boolean) -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var nextRevision = 0L

    private val fileChangeListener: (Path, Boolean) -> Unit = { path, removed ->
        if (removed) remove(path) else changed(path)
    }

    init {
        FileChangeNotifications.addListener(fileChangeListener)
    }

    fun isCacheablePath(path: Path): Boolean = !path.isCryptomatorContentPath

    fun get(path: Path): List<FileItem>? {
        if (path.isCryptomatorContentPath) return null
        return synchronized(lock) { listings[path] }
    }

    fun revision(path: Path): Long = synchronized(lock) { revisionLocked(path) }

    /** Returns false when this read was invalidated before it could be published. */
    fun put(path: Path, files: List<FileItem>, revision: Long, cacheable: Boolean = true): Boolean {
        synchronized(lock) {
            if (revisionLocked(path) != revision) return false
            if (!cacheable || path.isCryptomatorContentPath || files.any { it.isVaultLauncher }) {
                return true
            }
            // Keep a detached list so a caller cannot mutate the cached snapshot later.
            listings[path] = files.toList()
            return true
        }
    }

    fun getDirectoryContents(path: Path): DirectoryContents? {
        if (path.isCryptomatorContentPath) return null
        return synchronized(lock) { directoryContents[path] }
    }

    fun directoryContentsRevision(path: Path): Long = synchronized(lock) {
        contentsRevisionLocked(path)
    }

    /** Returns false when this read was invalidated before it could be published. */
    fun putDirectoryContents(
        path: Path, value: DirectoryContents, revision: Long, cacheable: Boolean = true
    ): Boolean = synchronized(lock) {
        if (contentsRevisionLocked(path) != revision) return@synchronized false
        if (!cacheable || path.isCryptomatorContentPath) return@synchronized true
        directoryContents[path] = value
        true
    }

    /** Invalidate this directory and descendants, plus ancestor listings and totals. */
    fun refresh(path: Path) {
        if (path.isCryptomatorContentPath) return
        synchronized(lock) {
            val revision = newRevision()
            listingSubtreeRevisions[path] = revision
            contentsSubtreeRevisions[path] = revision
            listings.keys.removeAll { isSameOrDescendant(it, path) }
            directoryContents.keys.removeAll { isSameOrDescendant(it, path) }
            var ancestor: Path? = path.parent
            while (ancestor != null) {
                listingRevisions[ancestor] = revision
                contentsRevisions[ancestor] = revision
                listings.remove(ancestor)
                directoryContents.remove(ancestor)
                ancestor = ancestor.parent
            }
        }
    }

    /** Invalidate a removed directory and its ancestors, keeping a filtered parent snapshot. */
    fun remove(path: Path) {
        if (path.isCryptomatorContentPath) {
            notifyListeners(path, true)
            return
        }
        synchronized(lock) {
            val revision = newRevision()
            listingSubtreeRevisions[path] = revision
            contentsSubtreeRevisions[path] = revision
            listings.keys.removeAll { isSameOrDescendant(it, path) }
            directoryContents.keys.removeAll { isSameOrDescendant(it, path) }

            val parent = path.parent
            if (parent != null) {
                listingRevisions[parent] = revision
                val cachedParent = listings[parent]
                if (cachedParent != null) {
                    listings[parent] = cachedParent.filterNot { it.path == path }
                }
            }
            var ancestor: Path? = path
            while (ancestor != null) {
                contentsRevisions[ancestor] = revision
                directoryContents.remove(ancestor)
                ancestor = ancestor.parent
            }
        }
        notifyListeners(path, true)
    }

    /** Invalidate a changed target, its parent listing, and ancestor directory totals. */
    fun changed(path: Path) {
        if (path.isCryptomatorContentPath) {
            notifyListeners(path, false)
            return
        }
        synchronized(lock) {
            val revision = newRevision()
            listingSubtreeRevisions[path] = revision
            contentsSubtreeRevisions[path] = revision
            listings.keys.removeAll { isSameOrDescendant(it, path) }
            directoryContents.keys.removeAll { isSameOrDescendant(it, path) }
            path.parent?.let { parent ->
                listingRevisions[parent] = revision
                listings.remove(parent)
            }
            var ancestor: Path? = path
            while (ancestor != null) {
                contentsRevisions[ancestor] = revision
                directoryContents.remove(ancestor)
                ancestor = ancestor.parent
            }
        }
        notifyListeners(path, false)
    }

    @MainThread
    fun addListener(listener: (Path, Boolean) -> Unit) {
        synchronized(lock) { listeners.add(listener) }
    }

    @MainThread
    fun removeListener(listener: (Path, Boolean) -> Unit) {
        synchronized(lock) { listeners.remove(listener) }
    }

    private fun revisionLocked(path: Path): Long {
        var revision = listingRevisions[path] ?: 0L
        var ancestor: Path? = path
        while (ancestor != null) {
            val subtreeRevision = listingSubtreeRevisions[ancestor] ?: 0L
            if (subtreeRevision > revision) revision = subtreeRevision
            ancestor = ancestor.parent
        }
        return revision
    }

    private fun contentsRevisionLocked(path: Path): Long {
        var revision = contentsRevisions[path] ?: 0L
        var ancestor: Path? = path
        while (ancestor != null) {
            val subtreeRevision = contentsSubtreeRevisions[ancestor] ?: 0L
            if (subtreeRevision > revision) revision = subtreeRevision
            ancestor = ancestor.parent
        }
        return revision
    }

    private fun newRevision(): Long = ++nextRevision

    private fun isSameOrDescendant(path: Path, root: Path): Boolean =
        path.fileSystem == root.fileSystem && (path == root || path.startsWith(root))

    private fun notifyListeners(path: Path, removed: Boolean) {
        val notify = {
            val currentListeners = synchronized(lock) { listeners.toList() }
            currentListeners.forEach { it(path, removed) }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) notify() else mainHandler.post(notify)
    }
}
