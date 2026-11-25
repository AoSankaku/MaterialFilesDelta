/* Copyright (c) 2026. All Rights Reserved. */

package me.zhanghai.android.files.cryptomator

import org.deltavault.core.LocalStore
import org.deltavault.core.RemoteStore
import org.deltavault.core.VaultCreator
import org.deltavault.core.VaultSession
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.Normalizer
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Creates or converts a folder without ever publishing plaintext inside a vault. */
internal object VaultTreeTransaction {
    private const val MAX_ENTRIES = 100_000
    private const val MAX_DEPTH = 64
    private const val MAX_DIRECTORY_ENTRIES = 10_000
    private const val MAX_FILE_BYTES = 1L shl 40
    private const val BUFFER_BYTES = 64 * 1024

    internal data class Result(val targetName: String, val plaintextBackupName: String?)
    internal data class VerifiedCopy(val files: Int, val directories: Int)
    internal class StageFailure(val stageName: String, cause: Throwable) :
        IOException("An incomplete encrypted staging folder may remain.", cause)
    internal class RecoveryRequired(
        val backupName: String,
        val targetName: String,
        cause: Throwable,
    ) : IOException("The plaintext recovery copy could not be restored safely.", cause)

    /** Provider I/O is closed before session keys when cancellation happens during encryption. */
    internal class Control(private val progress: (Int) -> Unit = {}) {
        private data class Tracked(val resource: AutoCloseable, val order: Int)
        private val cancelled = AtomicBoolean(false)
        private val lock = Any()
        private val resources = LinkedHashSet<Tracked>()
        private var mutationInProgress = false

        fun track(resource: AutoCloseable, closeOrder: Int = 0) {
            val closeNow = synchronized(lock) {
                if (cancelled.get() && (!mutationInProgress || closeOrder >= 2)) true else {
                    resources.add(Tracked(resource, closeOrder))
                    false
                }
            }
            if (closeNow) closeQuietly(resource)
        }

        fun release(resource: AutoCloseable) {
            synchronized(lock) { resources.removeAll { it.resource === resource } }
        }

        fun checkpoint() {
            if (cancelled.get()) throw IOException("Operation cancelled")
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Operation cancelled")
        }

        /** Protect only one rename or rollback; I/O and authentication remain cancellable. */
        fun beginMutation() {
            synchronized(lock) {
                if (cancelled.get()) throw IOException("Operation cancelled")
                check(!mutationInProgress) { "A vault metadata mutation is already in progress." }
                mutationInProgress = true
            }
        }

        /** Recovery renames remain safe after cancellation because the parent capability is retained. */
        fun beginRecoveryMutation() {
            synchronized(lock) {
                check(!mutationInProgress) { "A vault metadata mutation is already in progress." }
                mutationInProgress = true
            }
        }

        fun endMutation() {
            val toClose = synchronized(lock) {
                mutationInProgress = false
                if (cancelled.get()) drainResourcesLocked() else emptyList()
            }
            toClose.forEach { closeQuietly(it.resource) }
        }

        fun cancel(): Boolean {
            val toClose = synchronized(lock) {
                if (!cancelled.compareAndSet(false, true)) return true
                if (!mutationInProgress) {
                    drainResourcesLocked()
                } else {
                    // Renames do not use credentials; wipe those immediately even if Binder
                    // stalls, while retaining capabilities needed to finish or roll back safely.
                    resources.filter { it.order >= 2 }.also { resources.removeAll(it.toSet()) }
                }
            }
            toClose.forEach { closeQuietly(it.resource) }
            return true
        }

        private fun drainResourcesLocked(): List<Tracked> =
            resources.sortedBy { it.order }.also { resources.clear() }

        fun reportProgress(stage: Int) = progress(stage)
    }

    @Throws(IOException::class)
    fun create(
        parentTree: LocalStore.DocumentTree,
        targetName: String,
        password: CharArray,
        control: Control,
        scopedTree: (String) -> LocalStore.DocumentTree,
    ): Result = createStaged(parentTree, targetName, password, control, scopedTree) { session ->
        if (session.list("").isNotEmpty()) throw IOException("New vault root was unexpectedly non-empty.")
    }

    @Throws(IOException::class)
    fun copyVerified(
        parentTree: LocalStore.DocumentTree,
        sourceTree: LocalStore.DocumentTree,
        targetName: String,
        password: CharArray,
        control: Control,
        scopedTree: (String) -> LocalStore.DocumentTree,
    ): VerifiedCopy {
        var staged = false
        try {
            sourceTree.use {
                validateName(targetName)
                control.checkpoint()
                ensureNameAbsent(parentTree, parentTree.rootId(), targetName)
                val source = LocalStore.Document(sourceTree.rootId(), "source", true)
                val manifest = scanSource(sourceTree, source, control)
                staged = true
                createStaged(parentTree, targetName, password, control, scopedTree) { session ->
                    control.reportProgress(1)
                    val directoryIds = hashMapOf("" to "")
                    val nodes = HashMap<String, VaultSession.Node>()
                    writeDirectory(
                        sourceTree, manifest.groupBy { it.parentPath }, "", "", session, directoryIds,
                        nodes, control
                    )
                    control.reportProgress(2)
                    verifyEncryptedTree(session, manifest, directoryIds, nodes, control)
                    if (!sameManifest(manifest, scanSource(sourceTree, source, control))) {
                        throw IOException("The source folder changed during migration.")
                    }
                }
                val directories = manifest.count { it.document.directory }
                return VerifiedCopy(manifest.size - directories, directories)
            }
        } finally {
            if (!staged) closeQuietly(parentTree)
        }
    }

    private fun createStaged(
        parentTree: LocalStore.DocumentTree,
        targetName: String,
        password: CharArray,
        control: Control,
        scopedTree: (String) -> LocalStore.DocumentTree,
        populate: (VaultSession) -> Unit,
    ): Result {
        control.track(parentTree)
        var stage: LocalStore.Document? = null
        var stageTree: LocalStore.DocumentTree? = null
        var store: LocalStore? = null
        var session: VaultSession? = null
        try {
            validateName(targetName)
            control.checkpoint()
            control.reportProgress(0)
            val parentId = parentTree.rootId()
            ensureNameAbsent(parentTree, parentId, targetName)
            stage = createOwnedDirectory(parentTree, parentId, newStageName(parentTree, parentId))
            control.checkpoint()
            stageTree = scopedTree(stage.id)
            control.track(stageTree)
            store = LocalStore(stageTree)
            control.track(store)
            control.release(stageTree)
            session = VaultCreator.create(store, password)
            control.track(session, 1)
            control.checkpoint()
            populate(session)

            closeCrypto(control, store, session)
            store = null
            session = null
            stageTree = null
            control.checkpoint()
            control.beginMutation()
            val published = try {
                renameExact(parentTree, parentId, stage, targetName)
            } catch (renameFailure: RenameMismatch) {
                renameFailure.observed?.let { stage = it }
                throw renameFailure
            } finally {
                control.endMutation()
            }
            stage = null
            try {
                verifyPublishedVault(scopedTree, published.id, password, control)
            } catch (verificationFailure: Exception) {
                throw StageFailure(targetName, verificationFailure)
            }
            return Result(targetName, null)
        } catch (e: IOException) {
            if (stage != null && e !is StageFailure) throw StageFailure(stage.name, e)
            throw e
        } catch (e: RuntimeException) {
            val failure = IOException("Unable to create the Cryptomator vault.", e)
            if (stage != null) throw StageFailure(stage.name, failure)
            throw failure
        } finally {
            closeCrypto(control, store, session)
            if (store == null && stageTree != null) {
                control.release(stageTree)
                closeQuietly(stageTree)
            }
            control.release(parentTree)
            closeQuietly(parentTree)
        }
    }

    @Throws(IOException::class)
    fun encrypt(
        parentTree: LocalStore.DocumentTree,
        sourceTree: LocalStore.DocumentTree,
        source: LocalStore.Document,
        password: CharArray,
        control: Control,
        scopedTree: (String) -> LocalStore.DocumentTree,
    ): Result = encrypt(parentTree, sourceTree, source, password, control, scopedTree) { id, _ ->
        scopedTree(id)
    }

    @Throws(IOException::class)
    fun encrypt(
        parentTree: LocalStore.DocumentTree,
        sourceTree: LocalStore.DocumentTree,
        source: LocalStore.Document,
        password: CharArray,
        control: Control,
        scopedTree: (String) -> LocalStore.DocumentTree,
        backupSourceTree: (String, String) -> LocalStore.DocumentTree,
    ): Result {
        control.track(parentTree)
        control.track(sourceTree)
        var stage: LocalStore.Document? = null
        var stageTree: LocalStore.DocumentTree? = null
        var store: LocalStore? = null
        var session: VaultSession? = null
        var backup: LocalStore.Document? = null
        try {
            if (!source.directory || source.id != sourceTree.rootId()) throw IOException("Select one source folder.")
            validateName(source.name)
            control.checkpoint()
            val parentId = parentTree.rootId()
            val sourceBefore = findExactChild(parentTree, parentId, source.name, source.id, true)
            val manifest = scanSource(sourceTree, source, control)
            control.reportProgress(1)
            val stageName = newStageName(parentTree, parentId)
            stage = createOwnedDirectory(parentTree, parentId, stageName)
            control.checkpoint()
            stageTree = scopedTree(stage.id)
            control.track(stageTree)
            store = LocalStore(stageTree)
            control.track(store)
            control.release(stageTree)
            session = VaultCreator.create(store, password)
            control.track(session, 1)

            val directoryIds = HashMap<String, String>().apply { put("", "") }
            val nodes = HashMap<String, VaultSession.Node>()
            writeDirectory(sourceTree, manifest.groupBy { it.parentPath }, "", "", session, directoryIds, nodes, control)
            control.checkpoint()
            control.reportProgress(2)
            verifyEncryptedTree(session, manifest, directoryIds, nodes, control)
            control.checkpoint()
            if (!sameManifest(manifest, scanSource(sourceTree, source, control))) {
                throw IOException("The source folder changed while it was being encrypted.")
            }

            // Provider document IDs may change on rename. Close every child-scoped handle first.
            sourceTree.close()
            control.release(sourceTree)
            closeCrypto(control, store, session)
            store = null
            session = null
            stageTree = null
            control.checkpoint()

            val backupName = newBackupName(parentTree, parentId, source.name)
            var backupRenameFailure: Exception? = null
            control.beginMutation()
            try {
                backup = renameExact(parentTree, parentId, sourceBefore, backupName)
            } catch (renameFailure: Exception) {
                backupRenameFailure = renameFailure
            } finally {
                // Keep this capability alive through the cancellable backup verification so a
                // cancellation can restore the original without opening a new grant.
                control.release(parentTree)
                control.endMutation()
            }
            if (backupRenameFailure != null) {
                val renameFailure = backupRenameFailure
                val observed = (renameFailure as? RenameMismatch)?.observed
                val restored = if (observed != null) {
                    restoreSourceIfSafe(parentTree, parentId, observed, source.name, renameFailure, control)
                } else {
                    // A thrown provider call has no new document ID to prove whether it moved.
                    try {
                        findExactChild(parentTree, parentId, source.name, source.id, true)
                        true
                    } catch (_: Exception) {
                        false
                    }
                }
                if (!restored) throw RecoveryRequired(observed?.name ?: backupName, source.name, renameFailure)
                if (renameFailure is IOException) throw renameFailure
                throw IOException("Unable to move the source folder to its recovery copy.", renameFailure)
            }
            val retainedBackup = backup ?: throw IOException("The source recovery folder was not returned.")
            try {
                control.checkpoint()
                val retainedSource = backupSourceTree(retainedBackup.id, retainedBackup.name)
                control.track(retainedSource)
                try {
                    if (!sameContentManifest(manifest, scanSource(retainedSource, retainedBackup, control))) {
                        throw IOException("The source folder changed while it was being moved to its recovery copy.")
                    }
                } finally {
                    control.release(retainedSource)
                    closeQuietly(retainedSource)
                }
                ensureNameAbsent(parentTree, parentId, source.name)
                control.beginMutation()
                val published = try {
                    renameExact(parentTree, parentId, stage, source.name)
                } catch (renameFailure: RenameMismatch) {
                    renameFailure.observed?.let { stage = it }
                    throw renameFailure
                } finally {
                    control.endMutation()
                }
                stage = null
                try {
                    verifyPublishedVault(scopedTree, published.id, password, control)
                } catch (verificationFailure: Exception) {
                    throw RecoveryRequired(retainedBackup.name, source.name, verificationFailure)
                }
                return Result(source.name, retainedBackup.name)
            } catch (publishFailure: Exception) {
                if (publishFailure is RecoveryRequired) throw publishFailure
                val restored = restoreSourceIfSafe(parentTree, parentId, retainedBackup, source.name, publishFailure, control)
                if (!restored) throw RecoveryRequired(retainedBackup.name, source.name, publishFailure)
                if (publishFailure is IOException) throw publishFailure
                throw IOException("Unable to publish the encrypted folder.", publishFailure)
            }
        } catch (e: IOException) {
            if (stage != null && e !is StageFailure) throw StageFailure(stage.name, e)
            throw e
        } catch (e: RuntimeException) {
            val failure = IOException("Unable to encrypt the selected folder.", e)
            if (stage != null) throw StageFailure(stage.name, failure)
            throw failure
        } finally {
            closeCrypto(control, store, session)
            if (store == null && stageTree != null) {
                control.release(stageTree)
                closeQuietly(stageTree)
            }
            control.release(sourceTree)
            closeQuietly(sourceTree)
            control.release(parentTree)
            closeQuietly(parentTree)
        }
    }

    private data class Entry(
        val path: String,
        val parentPath: String,
        val document: LocalStore.Document,
        val size: Long,
        val digest: String?,
    )

    private fun sameManifest(first: List<Entry>, second: List<Entry>): Boolean {
        if (first.size != second.size) return false
        val firstByPath = first.associateBy { it.path }
        val secondByPath = second.associateBy { it.path }
        if (firstByPath.keys != secondByPath.keys) return false
        return firstByPath.all { (path, a) ->
            val b = secondByPath[path] ?: return@all false
            a.parentPath == b.parentPath && a.document.id == b.document.id &&
                a.document.name == b.document.name && a.document.directory == b.document.directory &&
                a.size == b.size && a.digest == b.digest
        }
    }

    private fun sameContentManifest(first: List<Entry>, second: List<Entry>): Boolean {
        if (first.size != second.size) return false
        val firstByPath = first.associateBy { it.path }
        val secondByPath = second.associateBy { it.path }
        if (firstByPath.keys != secondByPath.keys) return false
        return firstByPath.all { (path, a) ->
            val b = secondByPath[path] ?: return@all false
            a.parentPath == b.parentPath && a.document.name == b.document.name &&
                a.document.directory == b.document.directory && a.size == b.size && a.digest == b.digest
        }
    }

    private fun scanSource(
        tree: LocalStore.DocumentTree,
        root: LocalStore.Document,
        control: Control,
    ): List<Entry> {
        val entries = ArrayList<Entry>()
        val seenIds = HashSet<String>().apply { add(root.id) }
        var count = 0
        fun visit(parentId: String, parentPath: String, depth: Int) {
            control.checkpoint()
            val children = tree.children(parentId)
            if (children.size > MAX_DIRECTORY_ENTRIES) throw IOException("A source folder contains too many entries.")
            val names = HashSet<String>()
            val normalizedNames = HashSet<String>()
            for (document in children) {
                control.checkpoint()
                if (++count > MAX_ENTRIES) throw IOException("The source folder contains too many entries.")
                if (!seenIds.add(document.id)) throw IOException("The source provider returned a repeated document.")
                if (depth + 1 > MAX_DEPTH) throw IOException("The source folder is nested too deeply.")
                validateName(document.name)
                if (!names.add(document.name)) throw IOException("The source folder contains duplicate names.")
                val normalized = Normalizer.normalize(document.name, Normalizer.Form.NFC)
                if (!normalizedNames.add(normalized)) {
                    throw IOException("Source names collide after Unicode NFC normalization.")
                }
                if (!document.directory && (document.name == "vault.cryptomator" || document.name == "masterkey.cryptomator")) {
                    throw IOException("A folder that contains another Cryptomator vault cannot be converted.")
                }
                val path = if (parentPath.isEmpty()) document.name else parentPath + "/" + document.name
                if (document.directory) {
                    entries.add(Entry(path, parentPath, document, 0, null))
                    visit(document.id, path, depth + 1)
                } else {
                    val reader = tree.openReader(document.id)
                    val fileSize: Long
                    val fileDigest: String
                    try {
                        fileSize = reader.size()
                        if (fileSize < 0 || fileSize > MAX_FILE_BYTES) throw IOException("A source file exceeds the 1 TiB limit.")
                        fileDigest = digest(reader, fileSize, control)
                    } finally {
                        reader.close()
                    }
                    entries.add(Entry(path, parentPath, document, fileSize, fileDigest))
                }
            }
        }
        visit(root.id, "", 0)
        return entries
    }

    private fun writeDirectory(
        sourceTree: LocalStore.DocumentTree,
        childrenByParent: Map<String, List<Entry>>,
        parentPath: String,
        directoryId: String,
        session: VaultSession,
        directoryIds: MutableMap<String, String>,
        nodes: MutableMap<String, VaultSession.Node>,
        control: Control,
    ) {
        for (entry in childrenByParent[parentPath].orEmpty()) {
            control.checkpoint()
            if (entry.document.directory) {
                val node = session.createDirectoryNode(directoryId, entry.document.name)
                val clearId = node.directoryId ?: throw IOException("Unable to create an encrypted directory.")
                directoryIds[entry.path] = clearId
                nodes[entry.path] = node
                writeDirectory(sourceTree, childrenByParent, entry.path, clearId, session, directoryIds, nodes, control)
            } else {
                val reader = sourceTree.openReader(entry.document.id)
                if (reader.size() != entry.size) {
                    reader.close()
                    throw IOException("A source file changed while it was being encrypted.")
                }
                session.writeNew(directoryId, entry.document.name, reader)
            }
        }
    }

    private fun verifyEncryptedTree(
        session: VaultSession,
        manifest: List<Entry>,
        directoryIds: Map<String, String>,
        nodes: Map<String, VaultSession.Node>,
        control: Control,
    ) {
        val childrenByParent = manifest.groupBy { it.parentPath }
        val directories = listOf("") + manifest.asSequence().filter { it.document.directory }.map { it.path }.toList()
        for (path in directories) {
            control.checkpoint()
            val expected = childrenByParent[path].orEmpty()
            val actual = session.list(directoryIds[path] ?: throw IOException("Missing encrypted directory."))
            val actualByName = actual.associateBy { it.name }
            if (actual.size != expected.size || actualByName.size != actual.size) {
                throw IOException("Encrypted folder contents failed verification.")
            }
            for (entry in expected) {
                val normalizedName = Normalizer.normalize(entry.document.name, Normalizer.Form.NFC)
                val node = actualByName[normalizedName]
                    ?: throw IOException("Encrypted folder contents failed verification.")
                if (node.directory != entry.document.directory) throw IOException("Encrypted folder type failed verification.")
                if (entry.document.directory) {
                    val expectedNode = nodes[entry.path] ?: throw IOException("Encrypted directory failed verification.")
                    if (node.directoryId != expectedNode.directoryId) throw IOException("Encrypted directory ID failed verification.")
                } else {
                    val stream = session.openStream(node)
                    val buffer = ByteArray(BUFFER_BYTES)
                    try {
                        if (stream.size() != entry.size) throw IOException("Encrypted file size failed verification.")
                        val digest = MessageDigest.getInstance("SHA-256")
                        var position = 0L
                        while (position < entry.size) {
                            control.checkpoint()
                            val length = minOf(buffer.size.toLong(), entry.size - position).toInt()
                            val read = stream.read(position, buffer, 0, length)
                            if (read != length) throw IOException("Encrypted file ended before verification completed.")
                            digest.update(buffer, 0, read)
                            buffer.fill(0, 0, read)
                            position += read
                        }
                        if (hex(digest.digest()) != entry.digest) throw IOException("Encrypted file content failed verification.")
                    } finally {
                        buffer.fill(0)
                        stream.close()
                    }
                }
            }
        }
    }

    private fun digest(reader: RemoteStore.Reader, size: Long, control: Control): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_BYTES)
        try {
            var position = 0L
            while (position < size) {
                control.checkpoint()
                val length = minOf(buffer.size.toLong(), size - position).toInt()
                reader.readFully(position, buffer, 0, length)
                digest.update(buffer, 0, length)
                buffer.fill(0, 0, length)
                position += length
            }
            return hex(digest.digest())
        } finally {
            buffer.fill(0)
        }
    }

    private fun verifyPublishedVault(
        scopedTree: (String) -> LocalStore.DocumentTree,
        rootId: String,
        password: CharArray,
        control: Control,
    ) {
        control.checkpoint()
        val tree = scopedTree(rootId)
        control.track(tree)
        val store = try {
            LocalStore(tree)
        } catch (error: Exception) {
            control.release(tree)
            closeQuietly(tree)
            throw error
        }
        control.release(tree)
        control.track(store)
        var session: VaultSession? = null
        try {
            control.checkpoint()
            session = VaultSession.unlock(store, password)
            control.track(session, 1)
            control.checkpoint()
            session.list("")
            control.checkpoint()
        } finally {
            closeCrypto(control, store, session)
        }
    }

    private fun createOwnedDirectory(tree: LocalStore.DocumentTree, parentId: String, name: String): LocalStore.Document {
        ensureNameAbsent(tree, parentId, name)
        val beforeIds = tree.children(parentId).mapTo(HashSet()) { it.id }
        val created = tree.create(parentId, name, true)
        if (created.id.isBlank() || created.id in beforeIds || created.name != name || !created.directory) {
            throw IOException("The folder provider did not create the requested staging directory.")
        }
        return findExactChild(tree, parentId, name, created.id, true)
    }

    private fun renameExact(
        tree: LocalStore.DocumentTree,
        parentId: String,
        source: LocalStore.Document,
        newName: String,
    ): LocalStore.Document {
        validateName(newName)
        val before = tree.children(parentId)
        val current = before.singleOrNull {
            it.name == source.name && it.id == source.id && it.directory == source.directory
        } ?: throw IOException("The folder provider returned an unexpected document identity.")
        if (before.any { it.name == newName }) throw IOException("A folder with that name already exists.")
        val previousIds = before.mapTo(HashSet()) { it.id }
        val renamed = tree.rename(current.id, newName)
        if (renamed.id.isBlank() || renamed.directory != source.directory ||
            (renamed.id != current.id && renamed.id in previousIds)) {
            throw RenameMismatch(null, "The folder provider did not confirm the renamed document identity.")
        }
        val actual = tree.children(parentId).singleOrNull {
            it.id == renamed.id && it.directory == source.directory
        } ?: throw RenameMismatch(null, "The renamed document is not a child of the selected folder.")
        if (actual.name != newName || renamed.name != actual.name) {
            // Some providers silently suffix colliding names. Keep the verified actual identity
            // so conversion can restore or accurately report the retained plaintext copy.
            throw RenameMismatch(actual, "The folder provider did not use the exact requested name.")
        }
        return actual
    }

    private fun findExactChild(
        tree: LocalStore.DocumentTree,
        parentId: String,
        name: String,
        id: String,
        directory: Boolean,
    ): LocalStore.Document {
        val document = tree.children(parentId).filter { it.name == name }.singleOrNull()
            ?: throw IOException("The folder provider returned an unexpected directory entry.")
        if (document.id != id || document.directory != directory) throw IOException("The folder provider returned an unexpected document identity.")
        return document
    }

    private fun ensureNameAbsent(tree: LocalStore.DocumentTree, parentId: String, name: String) {
        if (tree.children(parentId).any { it.name == name }) throw IOException("A folder with that name already exists.")
    }

    private fun newStageName(tree: LocalStore.DocumentTree, parentId: String): String {
        repeat(8) {
            val name = ".cryptomator-stage-" + UUID.randomUUID()
            if (tree.children(parentId).none { it.name == name }) return name
        }
        throw IOException("Unable to allocate a unique encrypted staging folder.")
    }

    private fun newBackupName(tree: LocalStore.DocumentTree, parentId: String, sourceName: String): String {
        repeat(8) {
            val token = UUID.randomUUID().toString()
            val candidate = sourceName + ".plaintext-backup-" + token
            val name = if (candidate.toByteArray(StandardCharsets.UTF_8).size <= 255) candidate else "plaintext-backup-" + token
            if (tree.children(parentId).none { it.name == name }) return name
        }
        throw IOException("Unable to allocate a unique plaintext recovery folder.")
    }

    private fun restoreSourceIfSafe(
        parentTree: LocalStore.DocumentTree,
        parentId: String,
        backup: LocalStore.Document,
        sourceName: String,
        failure: Throwable,
        control: Control,
    ): Boolean {
        control.beginRecoveryMutation()
        try {
            if (parentTree.children(parentId).any { it.name == sourceName }) return false
            renameExact(parentTree, parentId, backup, sourceName)
            return true
        } catch (restoreFailure: Exception) {
            failure.addSuppressed(restoreFailure)
            return false
        } finally {
            control.endMutation()
        }
    }

    private class RenameMismatch(
        val observed: LocalStore.Document?,
        message: String,
        cause: Throwable? = null,
    ) : IOException(message, cause)

    private fun closeCrypto(control: Control, store: LocalStore?, session: VaultSession?) {
        if (store != null) {
            control.release(store)
            closeQuietly(store)
        }
        if (session != null) {
            control.release(session)
            closeQuietly(session)
        }
    }

    private fun validateName(name: String) {
        if (name.isEmpty() || name == "." || name == ".." || name.contains('/') || name.contains('\\') ||
            name.toByteArray(StandardCharsets.UTF_8).size > 255 || name.any { it.isISOControl() } ||
            hasUnpairedSurrogate(name)) {
            throw IOException("A folder or file name is not supported for conversion.")
        }
    }

    private fun hasUnpairedSurrogate(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val character = value[index]
            if (character.isHighSurrogate()) {
                if (index + 1 == value.length || !value[index + 1].isLowSurrogate()) return true
                index += 2
            } else {
                if (character.isLowSurrogate()) return true
                index++
            }
        }
        return false
    }

    private fun hex(bytes: ByteArray): String = try {
        bytes.joinToString("") { "%02x".format(it) }
    } finally {
        bytes.fill(0)
    }

    private fun closeQuietly(resource: AutoCloseable) {
        try {
            resource.close()
        } catch (_: Exception) {
            // Cleanup must continue if one provider handle fails to close.
        }
    }
}
