package me.zhanghai.android.files.cryptomator

import android.os.Build
import androidx.annotation.RequiresApi
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.charset.StandardCharsets
import java.security.DigestInputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java8.nio.file.Path
import me.zhanghai.android.files.provider.common.FileChangeNotifications
import me.zhanghai.android.files.provider.linux.LinuxPath
import me.zhanghai.android.files.solidexplorer.SolidExplorerWriteSettings
import me.zhanghai.android.files.solidexplorer.SolidExplorerWritesDisabledException
import org.deltavault.core.LocalStore

internal data class VaultBackupGeneration(
    val directory: Path,
    val vaultName: String,
    val solid: Boolean,
    val digest: String
)

/** Backs up the raw tree. The digest covers names, file contents, and empty directories. */
@RequiresApi(Build.VERSION_CODES.O)
internal object VaultBackupOperations {
    private const val MANIFEST = ".vault-backup-v1"
    private const val GENERATION_PREFIX = "vault-backup-"
    private const val MAX_DEPTH = 250
    private val generationName = Regex("vault-backup-[0-9]{8}-[0-9]{6}-[a-f0-9]{8}")
    private val manifestDigest = Regex("[a-f0-9]{64}")
    private val solidMarkerName = Regex("(?:[A-Za-z0-9_-]{6}|[A-Za-z0-9_-]{27})={0,2}")

    class UnsupportedLocation : IOException()
    class ChangedBackup : IOException()
    class TargetExists : IOException()
    class VaultUnlocked : IOException()

    fun backup(
        source: Path,
        solid: Boolean,
        destination: Path,
        sessions: CryptomatorSessions
    ): Path {
        val sourcePath = requireLocal(source)
        val parent = requireOrdinary(destination)
        val sourceParent = sourcePath.parent ?: throw UnsupportedLocation()
        if (parent.startsWith(sourcePath) || hasEncryptedAncestor(sourceParent)) {
            throw UnsupportedLocation()
        }
        val lock = sessions.reserveLockedRoot(sourcePath) ?: throw VaultUnlocked()
        lock.use {
            LocalDocumentTree(sourcePath.toString(), false).use { sourceTree ->
                val sourceName = checkNotNull(sourcePath.fileName).toString()
                checkVaultLayout(sourceTree, sourceTree.rootId(), sourceName, solid)
                val format = if (solid) "solid" else "cryptomator"
                return publish(parent, newGenerationName()) { targetTree, stage, owned ->
                    val vault = targetTree.create(stage.id, sourceName, true)
                    owned += vault
                    val digest = copyAndVerify(sourcePath, sourceTree, CopyTarget(targetTree, vault.id, owned))
                    val manifest = targetTree.create(stage.id, MANIFEST, false)
                    owned += manifest
                    targetTree.write(manifest.id, "$format\n$digest\n".toByteArray(StandardCharsets.US_ASCII))
                    val children = targetTree.children(stage.id)
                    if (children.size != 2 || children.none { it.id == manifest.id } ||
                        children.none { it.id == vault.id } ||
                        readManifest(targetTree, manifest.id) != (format to digest)) throw ChangedBackup()
                }
            }
        }
    }

    fun generations(directory: Path): List<VaultBackupGeneration> {
        val parent = requireOrdinary(directory)
        LocalDocumentTree(parent.toString(), false).use { tree ->
            return tree.children(tree.rootId()).asSequence()
                .filter { it.directory && generationName.matches(it.name) }
                .sortedByDescending { it.name }
                .mapNotNull { candidate ->
                    val child = parent.resolve(candidate.name)
                    try {
                        tree.scope(candidate.id, false).use { loadGeneration(child, it) }
                    } catch (_: IOException) {
                        checkInterrupted()
                        null
                    }
                }
                .toList()
        }
    }

    fun restore(
        generation: VaultBackupGeneration,
        destination: Path,
        inputName: String,
        sessions: CryptomatorSessions,
        writeSettings: SolidExplorerWriteSettings? = null
    ): Path {
        val permission = if (generation.solid) {
            (writeSettings ?: throw SolidExplorerWritesDisabledException()).also { it.checkAllowed() }
        } else null
        val parent = requireOrdinary(destination)
        val backupPath = requireLocal(generation.directory)
        if (parent.startsWith(backupPath)) throw UnsupportedLocation()
        val targetName = restoreName(inputName, generation.solid)
        LocalDocumentTree(backupPath.toString(), false).use { backupTree ->
            if (loadGeneration(backupPath, backupTree) != generation) throw ChangedBackup()
            val vault = backupTree.children(backupTree.rootId())
                .singleOrNull { it.directory && it.name == generation.vaultName } ?: throw ChangedBackup()
            val vaultPath = backupPath.resolve(vault.name)
            val lock = sessions.reserveLockedRoot(vaultPath) ?: throw VaultUnlocked()
            lock.use {
                backupTree.scope(vault.id, false).use { sourceTree ->
                    return publish(parent, targetName, permission) { targetTree, stage, owned ->
                        val digest = copyAndVerify(vaultPath, sourceTree, CopyTarget(targetTree, stage.id, owned))
                        if (digest != generation.digest || loadGeneration(backupPath, backupTree) != generation) {
                            throw ChangedBackup()
                        }
                    }
                }
            }
        }
    }

    fun restoreName(inputName: String, solid: Boolean): String {
        val name = inputName.trim()
        if (name.isEmpty() || name == "." || name == ".." ||
            name.any { it == '/' || it == '\\' || it.isISOControl() } ||
            !StandardCharsets.UTF_8.newEncoder().canEncode(name)) throw IllegalArgumentException()
        val finalName = if (solid && !name.endsWith(".sec", ignoreCase = true)) "$name.sec" else name
        if (finalName.toByteArray(StandardCharsets.UTF_8).size > 255 ||
            finalName.startsWith(".vault-backup-") || generationName.matches(finalName) ||
            (!solid && finalName.endsWith(".sec", ignoreCase = true))) throw IllegalArgumentException()
        return finalName
    }

    private fun loadGeneration(path: Path, tree: LocalDocumentTree): VaultBackupGeneration {
        val children = tree.children(tree.rootId())
        if (children.size != 2) throw ChangedBackup()
        val manifest = children.singleOrNull { !it.directory && it.name == MANIFEST } ?: throw ChangedBackup()
        val vault = children.singleOrNull { it.directory } ?: throw ChangedBackup()
        val (format, digest) = readManifest(tree, manifest.id)
        val solid = format == "solid"
        checkVaultLayout(tree, vault.id, vault.name, solid)
        return VaultBackupGeneration(path, vault.name, solid, digest)
    }

    private fun readManifest(tree: LocalDocumentTree, id: String): Pair<String, String> =
        tree.openReader(id).use { reader ->
            val size = reader.size()
            if (size !in 1L..80L) throw ChangedBackup()
            val bytes = ByteArray(size.toInt())
            reader.readFully(0, bytes, 0, bytes.size)
            val lines = String(bytes, StandardCharsets.US_ASCII).split('\n')
            if (lines.size != 3 || lines[2].isNotEmpty() || !manifestDigest.matches(lines[1]) ||
                (lines[0] != "solid" && lines[0] != "cryptomator")) throw ChangedBackup()
            lines[0] to lines[1]
        }

    private fun checkVaultLayout(tree: LocalDocumentTree, id: String, name: String, solid: Boolean) {
        val children = tree.children(id)
        if (solid) {
            if (!name.endsWith(".sec", ignoreCase = true) || !children.any {
                    !it.directory && solidMarkerName.matches(it.name) &&
                        tree.openReader(it.id).use { reader -> reader.size() == 36L }
                }) throw ChangedBackup()
        } else {
            val files = children.filterNot { it.directory }.map { it.name }.toSet()
            if ("vault.cryptomator" !in files || "masterkey.cryptomator" !in files ||
                children.none { it.name == "d" && it.directory }) throw ChangedBackup()
        }
    }

    private fun publish(
        parent: LinuxPath,
        name: String,
        writeSettings: SolidExplorerWriteSettings? = null,
        copy: (LocalDocumentTree, LocalStore.Document, MutableList<LocalStore.Document>) -> Unit
    ): Path {
        LocalDocumentTree(parent.toString(), true).use { tree ->
            if (tree.children(tree.rootId()).any { it.name == name }) throw TargetExists()
            val stageName = ".vault-backup-stage-${UUID.randomUUID()}"
            val stage = if (writeSettings != null) {
                writeSettings.withWriteAccess { tree.create(tree.rootId(), stageName, true) }
            } else tree.create(tree.rootId(), stageName, true)
            val owned = mutableListOf(stage)
            var published = false
            try {
                copy(tree, stage, owned)
                checkCurrentRoot(parent, tree)
                checkInterrupted()
                // rename uses the kernel's no-replace operation. Never remove an existing target.
                val renamed = if (writeSettings != null) {
                    writeSettings.withWriteAccess { tree.rename(stage.id, name) }
                } else tree.rename(stage.id, name)
                published = true
                val output = parent.resolve(name)
                tree.scope(renamed.id, false).use { checkCurrentRoot(output, it) }
                FileChangeNotifications.changed(parent)
                return output
            } finally {
                if (!published) cleanup(tree, owned)
            }
        }
    }

    private fun copyAndVerify(
        sourcePath: Path,
        source: LocalDocumentTree,
        target: CopyTarget
    ): String {
        val digest = digestTree(source, source.rootId(), target, 0)
        // Re-read both trees independently, including sources that change without a size change.
        if (!digest.contentEquals(digestTree(target.tree, target.id, null, 0)) ||
            !digest.contentEquals(digestTree(source, source.rootId(), null, 0))) {
            throw ChangedBackup()
        }
        checkCurrentRoot(sourcePath, source)
        return digest.joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
    }

    private data class CopyTarget(
        val tree: LocalDocumentTree,
        val id: String,
        val owned: MutableList<LocalStore.Document>
    ) {
        fun create(document: LocalStore.Document): CopyTarget {
            val child = tree.create(id, document.name, document.directory)
            owned += child
            return copy(id = child.id)
        }
    }

    private fun digestTree(
        tree: LocalDocumentTree,
        id: String,
        target: CopyTarget?,
        depth: Int
    ): ByteArray {
        if (depth > MAX_DEPTH) throw IOException("Backup contains too many nested directories.")
        val digest = MessageDigest.getInstance("SHA-256")
        for (entry in tree.children(id).sortedBy { it.name }) {
            checkInterrupted()
            val child = target?.create(entry)
            val name = entry.name.toByteArray(StandardCharsets.UTF_8)
            digest.update(if (entry.directory) 0.toByte() else 1.toByte())
            digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(name.size).array())
            digest.update(name)
            digest.update(
                if (entry.directory) digestTree(tree, entry.id, child, depth + 1)
                else digestFile(tree, entry.id, child)
            )
        }
        return digest.digest()
    }

    private fun digestFile(tree: LocalDocumentTree, id: String, target: CopyTarget?): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val size = tree.openReader(id).use { it.size() }
        DigestInputStream(tree.read(id), digest).use { input ->
            if (target != null) {
                Channels.newChannel(input).use { target.tree.write(target.id, it, size) }
            } else {
                val buffer = ByteArray(32 * 1024)
                var total = 0L
                while (true) {
                    checkInterrupted()
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0 || read > size - total) throw ChangedBackup()
                    total += read
                }
                if (total != size) throw ChangedBackup()
            }
        }
        return digest.digest()
    }

    private fun checkCurrentRoot(path: Path, tree: LocalDocumentTree) {
        LocalDocumentTree(path.toString(), false).use {
            // Scopes retain the parent tree's generated identity suffix.
            if (it.rootId() != tree.rootId().substringBefore(":g")) throw ChangedBackup()
        }
    }

    private fun cleanup(tree: LocalDocumentTree, owned: List<LocalStore.Document>) {
        val interrupted = Thread.interrupted()
        try {
            for (document in owned.asReversed()) {
                try {
                    if (document.directory) tree.deleteEmptyDirectory(document.id)
                    else tree.delete(document.id)
                } catch (_: IOException) {
                    // An entry with a changed identity is never removed.
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun requireLocal(path: Path): LinuxPath {
        val local = path.toAbsolutePath().normalize() as? LinuxPath ?: throw UnsupportedLocation()
        try {
            LocalVaultAccess.documentIdForPath(local.toString())
            if (local.isRootRequired(false) || CryptomatorVault.resolveRealPath(local) != local) {
                throw UnsupportedLocation()
            }
        } catch (error: InterruptedIOException) {
            throw error
        } catch (_: Exception) {
            throw UnsupportedLocation()
        }
        return local
    }

    private fun requireOrdinary(path: Path): LinuxPath {
        val local = requireLocal(path)
        if (hasEncryptedAncestor(local) || generateSequence<Path>(local) { it.parent }.any {
                generationName.matches(it.fileName?.toString().orEmpty())
            }) throw UnsupportedLocation()
        return local
    }

    private fun hasEncryptedAncestor(path: Path): Boolean =
        CryptomatorVault.findContainingVault(path) != null ||
            generateSequence(path) { it.parent }.any { it.isSolidExplorerFolderLocation }

    private fun newGenerationName(): String {
        val clock = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return GENERATION_PREFIX + clock.format(Date()) + "-" + UUID.randomUUID().toString().take(8)
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
    }
}
