/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filejob

import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.cryptomator.CryptomatorVault
import me.zhanghai.android.files.cryptomator.RawVaultWarningRegistry
import me.zhanghai.android.files.cryptomator.isRawVaultCiphertextPath
import me.zhanghai.android.files.provider.webdav.isWebDavPath

/** Shares definitive WebDAV metadata checks between siblings for one preflight scan. */
internal class RawVaultMutationScan {
    private val checkedDirectories = linkedSetOf<Path>()
    private val checkedRoots = object : LinkedHashMap<Path, Boolean>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Path, Boolean>): Boolean =
            size > MAX_CHECKED_ROOTS
    }

    fun isRawCiphertext(
        path: Path,
        attributes: BasicFileAttributes? = null,
        isDirectory: Boolean = attributes?.isDirectory == true
    ): Boolean {
        if (!path.isWebDavPath) return path.isRawVaultCiphertextPath

        // WebDAV has no real-path resolution. A single lexical walk checks the path and all
        // parents. A missing ancestor's exact result says nothing about sibling HTTP routes.
        for (candidate in generateSequence(path) { it.parent }) {
            if (candidate != path || isDirectory) checkedDirectories.add(candidate)
            val isRoot = checkedRoots[candidate] ?: CryptomatorVault.probeVaultRoot(
                candidate, attributes.takeIf { candidate == path }
            )?.also { checkedRoots[candidate] = it }
            if (isRoot == true) return true
        }
        return RawVaultWarningRegistry.contains(path)
    }

    // Check each visited directory again before authorizing mutations. A marker could
    // have appeared after the directory was first examined during a long scan.
    fun findCurrentVaultRoot(): Path? = checkedDirectories.firstOrNull {
        CryptomatorVault.isVaultRoot(it) || RawVaultWarningRegistry.contains(it)
    }

    fun clear() {
        checkedRoots.clear()
        checkedDirectories.clear()
    }

    private companion object {
        const val MAX_CHECKED_ROOTS = 256
    }
}
