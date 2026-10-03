/*
 * Copyright (c) 2026 Cryptomator vault integration contributors.
 * All Rights Reserved.
 */

package me.zhanghai.android.files.cryptomator

import java8.nio.file.Path
import java.io.IOException
import me.zhanghai.android.files.provider.document.isDocumentPath

/** A transient authorization to display the raw files below one confirmed vault root. */
internal class RawVaultBrowseScope private constructor(val root: Path) {
    fun allows(path: Path): Boolean {
        if (path.fileSystem != root.fileSystem) return false
        val canonicalPath = canonicalize(path, allowMissing = false) ?: return false
        return isWithinRoot(canonicalPath)
    }

    /** Used for mutation warnings when a destination does not exist yet. */
    fun allowsForWarning(path: Path): Boolean {
        if (path.fileSystem != root.fileSystem) return false
        val canonicalPath = canonicalize(path, allowMissing = true) ?: return false
        if (isWithinRoot(canonicalPath)) return true
        return allowsDirectoryEntryForWarning(path)
    }

    private fun allowsDirectoryEntryForWarning(path: Path): Boolean {
        val parent = path.parent ?: return false
        val canonicalParent = canonicalize(parent, allowMissing = true) ?: return false
        if (!isWithinRoot(canonicalParent)) return false
        val fileName = path.fileName ?: return false
        return isWithinRoot(canonicalParent.resolve(fileName))
    }

    private fun isWithinRoot(path: Path): Boolean = path == root || path.startsWith(root)

    private fun canonicalize(path: Path, allowMissing: Boolean): Path? {
        // SAF document providers do not implement toRealPath(), but their paths are document-ID
        // ancestry within one tree and do not expose filesystem symlinks. Normalize their
        // provider path directly while keeping filesystem identity checks above.
        if (path.isDocumentPath) {
            return try {
                path.toAbsolutePath().normalize()
            } catch (_: UnsupportedOperationException) {
                null
            } catch (_: SecurityException) {
                null
            }
        }
        var candidate: Path? = path
        val unresolvedParts = mutableListOf<Path>()
        while (candidate != null) {
            val canonicalCandidate = try {
                CryptomatorVault.resolveRealPath(candidate)
            } catch (_: IOException) {
                if (!allowMissing) return null
                val fileName = candidate.fileName ?: return null
                unresolvedParts.add(fileName)
                candidate = candidate.parent
                continue
            } catch (_: UnsupportedOperationException) {
                return null
            } catch (_: SecurityException) {
                return null
            }
            var canonicalPath = canonicalCandidate
            for (part in unresolvedParts.asReversed()) {
                canonicalPath = when (part.toString()) {
                    "." -> canonicalPath
                    ".." -> canonicalPath.parent ?: return null
                    else -> canonicalPath.resolve(part)
                }
            }
            return canonicalPath
        }
        return null
    }

    companion object {
        fun create(root: Path): RawVaultBrowseScope? {
            if (root.isDocumentPath) {
                val canonicalRoot = try {
                    root.toAbsolutePath().normalize()
                } catch (_: UnsupportedOperationException) {
                    return null
                } catch (_: SecurityException) {
                    return null
                }
                return RawVaultBrowseScope(canonicalRoot)
            }
            val canonicalRoot = try {
                CryptomatorVault.resolveRealPath(root)
            } catch (_: IOException) {
                return null
            } catch (_: UnsupportedOperationException) {
                return null
            } catch (_: SecurityException) {
                return null
            }
            return RawVaultBrowseScope(canonicalRoot)
        }
    }
}

/** Tracks active raw scopes only so destructive jobs can keep warning after vault markers change. */
internal object RawVaultWarningRegistry {
    private val scopes = mutableMapOf<Path, Pair<RawVaultBrowseScope, Int>>()

    @Synchronized
    fun register(scope: RawVaultBrowseScope) {
        val (registeredScope, count) = scopes[scope.root] ?: (scope to 0)
        scopes[scope.root] = registeredScope to count + 1
    }

    @Synchronized
    fun unregister(scope: RawVaultBrowseScope) {
        val entry = scopes[scope.root] ?: return
        if (entry.second == 1) {
            scopes.remove(scope.root)
        } else {
            scopes[scope.root] = entry.first to entry.second - 1
        }
    }

    @Synchronized
    fun contains(path: Path): Boolean = scopes.values.any { (scope, _) ->
        scope.allowsForWarning(path)
    }
}

/** Keeps nested explicit grants active until navigation leaves each confirmed root. */
internal class RawVaultBrowseScopeStack {
    private val scopes = mutableListOf<RawVaultBrowseScope>()

    val active: RawVaultBrowseScope?
        get() = scopes.lastOrNull()

    val outermost: RawVaultBrowseScope?
        get() = scopes.firstOrNull()

    fun push(scope: RawVaultBrowseScope): Boolean {
        val current = active
        if (current?.root == scope.root) return true
        if (current != null && !current.allows(scope.root)) return false
        scopes.add(scope)
        RawVaultWarningRegistry.register(scope)
        return true
    }

    fun retainScopesContaining(path: Path) {
        while (true) {
            val current = active ?: return
            if (current.allows(path)) return
            scopes.removeAt(scopes.lastIndex)
            RawVaultWarningRegistry.unregister(current)
        }
    }

    fun clear() {
        scopes.asReversed().forEach { RawVaultWarningRegistry.unregister(it) }
        scopes.clear()
    }
}

/** True when [path] is inside the one raw vault tree explicitly opened by the user. */
internal fun isAllowedRawVaultPath(path: Path, rawVaultScope: RawVaultBrowseScope?): Boolean =
    rawVaultScope?.allows(path) == true

/** True when a plain filesystem path belongs to a detected encrypted vault. */
internal val Path.isRawVaultCiphertextPath: Boolean
    get() = CryptomatorVault.findContainingVault(this) != null ||
        (parent?.let { CryptomatorVault.findContainingVault(it) } != null) ||
        RawVaultWarningRegistry.contains(this)
