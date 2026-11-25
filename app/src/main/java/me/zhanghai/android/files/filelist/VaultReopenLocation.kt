package me.zhanghai.android.files.filelist

import java8.nio.file.Path
import me.zhanghai.android.files.cryptomator.cryptomatorVaultRoot
import me.zhanghai.android.files.cryptomator.CryptomatorSessions
import me.zhanghai.android.files.cryptomator.isCryptomatorPath
import me.zhanghai.android.files.cryptomator.isLockedCryptomatorPath
import me.zhanghai.android.files.cryptomator.mountedVaultEntry
import me.zhanghai.android.files.cryptomator.VaultPaneResume
import me.zhanghai.android.files.cryptomator.vaultResumeDirectory

/** Holds already-known directories and, after a restart, an encrypted continuation. */
internal class VaultReopenLocation(
    val root: Path,
    private val directories: List<String>,
    private val encryptedChild: ByteArray? = null
) {
    fun decrypted(mountedRoot: Path, codec: VaultPaneResume): VaultReopenLocation? =
        if (directories.isNotEmpty()) this
        else encryptedChild?.let { codec.open(mountedRoot, it) }?.let { fromLayer(root, it) }

    fun directoryIn(mountedRoot: Path): Path = mountedRoot.resolve(directories.first())

    fun afterOpening(directory: Path): VaultReopenLocation? =
        if (directories.size > 1 || encryptedChild != null) {
            VaultReopenLocation(directory, directories.drop(1), encryptedChild)
        } else null

    companion object {
        fun fromLayer(root: Path, layer: VaultPaneResume.Layer): VaultReopenLocation =
            VaultReopenLocation(root, listOf(layer.directory), layer.encryptedChild)

        fun capture(
            path: Path, previous: VaultReopenLocation?, locking: CryptomatorSessions.Entry? = null
        ): VaultReopenLocation? {
            var directory = path.vaultResumeDirectory() ?: return previous
            val remaining = previous?.takeIf { it.root == directory }
            val closed = mutableListOf<String>()
            while (directory.isLockedCryptomatorPath || locking != null &&
                generateSequence(directory) { if (it.isCryptomatorPath) it.cryptomatorVaultRoot else null }
                    .any { mountedVaultEntry(it) === locking }) {
                val absolute = directory.toAbsolutePath().normalize()
                closed += absolute.root.relativize(absolute).toString()
                directory = directory.cryptomatorVaultRoot
            }
            return if (closed.isEmpty()) previous else VaultReopenLocation(
                directory, closed.asReversed() + remaining?.directories.orEmpty(), remaining?.encryptedChild
            )
        }
    }
}
