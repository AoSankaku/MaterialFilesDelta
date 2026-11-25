package me.zhanghai.android.files.filelist

import java8.nio.file.Path
import me.zhanghai.android.files.cryptomator.cryptomatorVaultRoot
import me.zhanghai.android.files.cryptomator.CryptomatorSessions
import me.zhanghai.android.files.cryptomator.isCryptomatorPath
import me.zhanghai.android.files.cryptomator.isLockedCryptomatorPath
import me.zhanghai.android.files.cryptomator.mountedVaultEntry
import me.zhanghai.android.files.provider.archive.archiveFile
import me.zhanghai.android.files.provider.archive.isArchivePath

/** A pane's directory names are kept in memory and resolved only after each vault is reopened. */
internal class VaultReopenLocation(val root: Path, private val directories: List<String>) {
    fun directoryIn(mountedRoot: Path): Path = mountedRoot.resolve(directories.first())

    fun afterOpening(directory: Path): VaultReopenLocation? =
        if (directories.size > 1) VaultReopenLocation(directory, directories.drop(1)) else null

    companion object {
        fun capture(
            path: Path, previous: VaultReopenLocation?, locking: CryptomatorSessions.Entry? = null
        ): VaultReopenLocation? {
            var directory = path
            while (directory.isArchivePath) directory = directory.archiveFile
            if (directory != path) directory = directory.parent ?: return null
            val remaining = previous?.takeIf { it.root == directory }?.directories.orEmpty()
            val closed = mutableListOf<String>()
            while (directory.isLockedCryptomatorPath || locking != null &&
                generateSequence(directory) { if (it.isCryptomatorPath) it.cryptomatorVaultRoot else null }
                    .any { mountedVaultEntry(it) === locking }) {
                val absolute = directory.toAbsolutePath().normalize()
                closed += absolute.root.relativize(absolute).toString()
                directory = directory.cryptomatorVaultRoot
            }
            return if (closed.isEmpty()) previous else VaultReopenLocation(directory, closed.asReversed() + remaining)
        }
    }
}
