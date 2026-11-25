/* Copyright (c) 2026 Cryptomator vault integration contributors. */

package me.zhanghai.android.files.cryptomator

import java.io.IOException
import java.io.InputStream
import java8.nio.file.Path
import me.zhanghai.android.files.provider.linux.isLinuxPath
import me.zhanghai.android.files.solidexplorer.SolidExplorerFolder
import org.deltavault.core.LocalStore
import org.deltavault.core.RemoteStore

/** Copies an unlocked Solid Explorer folder directly into a new local Cryptomator vault. */
internal object VaultMigration {
    fun supportsSource(path: Path): Boolean =
        path is CryptomatorPath && path == path.root && path.isSolidExplorerExportable &&
            path.cryptomatorVaultRoot.isLinuxPath

    fun supportsDestination(parent: Path, source: Path): Boolean =
        parent.isLinuxPath && parent.isAbsolute && parent == parent.normalize() &&
            !parent.startsWith(source.cryptomatorVaultRoot.toAbsolutePath().normalize()) &&
            !parent.isRawVaultCiphertextPath &&
            generateSequence(parent) { it.parent }.none { it.isSolidExplorerFolderLocation }

    fun copy(
        source: Path,
        destinationParent: Path,
        name: String,
        password: CharArray,
        control: VaultTreeTransaction.Control,
    ): VaultTreeTransaction.VerifiedCopy {
        if (!supportsSource(source)) throw IOException("The Solid Explorer source is unavailable.")
        if (!supportsDestination(destinationParent, source) ||
            !CryptomatorCreateActivity.isSupported(destinationParent)
        ) {
            throw IOException("The vault destination is unavailable.")
        }
        val folder = mountedVaultEntry(source)?.solidFolder
            ?: throw IOException("The Solid Explorer source is unavailable.")
        val sourceTree = SourceTree(folder)
        val targetTree = LocalDocumentTree(destinationParent.toString())
        val result = VaultTreeTransaction.copyVerified(
            targetTree, sourceTree, name, password, control
        ) { targetTree.scope(it, true) }
        CryptomatorCreateActivity.notifyCreatedVault(destinationParent.resolve(name))
        return result
    }

    /** Borrows the unlocked session. Closing this view never closes or mutates the source folder. */
    private class SourceTree(private val folder: SolidExplorerFolder) : LocalStore.DocumentTree {
        private val entries = mutableMapOf<String, SolidExplorerFolder.Entry>()

        override fun rootId(): String = "migration-root"

        override fun children(id: String): List<LocalStore.Document> {
            val parent = if (id == rootId()) null else entry(id)
            return folder.list(parent).map { child ->
                if (child.isDirectory && child.name.endsWith(".sec", ignoreCase = true)) {
                    throw IOException("A nested encrypted folder must be migrated separately.")
                }
                entries[child.document.id] = child
                LocalStore.Document(child.document.id, child.name, child.isDirectory)
            }
        }

        override fun openReader(id: String): RemoteStore.Reader = folder.openReader(entry(id))

        override fun read(id: String): InputStream = unavailable()
        override fun write(id: String, ciphertext: ByteArray): Unit = unavailable()
        override fun create(parentId: String, name: String, directory: Boolean): LocalStore.Document =
            unavailable()
        override fun rename(id: String, newName: String): LocalStore.Document = unavailable()
        override fun delete(id: String): Unit = unavailable()
        override fun close() = entries.clear()

        private fun entry(id: String): SolidExplorerFolder.Entry =
            entries[id] ?: throw IOException("The migration entry is unavailable.")

        private fun unavailable(): Nothing = throw IOException("This migration source is read-only.")
    }
}
