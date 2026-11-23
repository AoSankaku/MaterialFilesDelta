/*
 * Copyright (c) 2026 Cryptomator vault integration contributors.
 * All Rights Reserved.
 */

package me.zhanghai.android.files.cryptomator

import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.ReadableByteChannel
import java.util.concurrent.CancellationException
import java8.nio.file.Files
import java8.nio.file.LinkOption
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.filejob.FileJob
import me.zhanghai.android.files.filejob.postSolidExplorerExportNotification
import me.zhanghai.android.files.provider.common.FileChangeNotifications
import me.zhanghai.android.files.provider.common.newDirectoryStream
import me.zhanghai.android.files.provider.common.readAttributes
import me.zhanghai.android.files.provider.linux.isLinuxPath
import org.deltavault.core.LocalStore
import org.deltavault.core.RemoteStore

/** Explicitly copies decrypted Solid Explorer content to a new local tree. */
class SolidExplorerExportFileJob(
    private val sources: List<Path>,
    private val targetDirectory: Path
) : FileJob() {
    @Throws(IOException::class)
    override fun run() {
        var tree: LocalDocumentTree? = null
        var changedTarget: Path? = null
        var changed = false
        try {
            postSolidExplorerExportNotification()
            requireValidSelection()
            val target = targetDirectory.toAbsolutePath().normalize()
            if (!target.isLinuxPath || target.isRawVaultCiphertextPath) throw IOException()
            if (generateSequence(target) { it.parent }.any { it.isSolidExplorerFolderLocation }) {
                throw IOException()
            }
            changedTarget = target
            for (source in sources) {
                val rawRoot = source.cryptomatorVaultRoot.toAbsolutePath().normalize()
                if (target.startsWith(rawRoot)) throw IOException()
            }

            val targetTree = LocalDocumentTree(target.toString())
            tree = targetTree
            for (source in sources) {
                val created = mutableListOf<LocalStore.Document>()
                try {
                    exportEntry(source, targetTree.rootId(), targetTree, created, 0)
                } catch (error: Exception) {
                    changed = changed || created.isNotEmpty()
                    rollback(targetTree, created)
                    throw sanitizedFailure(error)
                }
                changed = changed || created.isNotEmpty()
            }
        } catch (_: InterruptedIOException) {
            throw cancelled()
        } catch (_: Exception) {
            throw IOException(FAILURE_MESSAGE)
        } finally {
            tree?.close()
            if (changed) changedTarget?.let { FileChangeNotifications.changed(it) }
        }
    }

    @Throws(IOException::class)
    private fun requireValidSelection() {
        if (sources.isEmpty() || !targetDirectory.isLinuxPath) throw IOException()
        for (source in sources) {
            if (!source.isSolidExplorerExportable) throw IOException()
        }
    }

    @Throws(IOException::class)
    private fun exportEntry(
        source: Path,
        targetParentId: String,
        targetTree: LocalDocumentTree,
        created: MutableList<LocalStore.Document>,
        depth: Int
    ) {
        checkNotInterrupted()
        if (depth > MAX_DIRECTORY_DEPTH || !source.isSolidExplorerExportable) throw IOException()
        val name = source.fileName?.toString() ?: throw IOException()
        validateName(name)
        val attributes = source.readAttributes(
            BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
        )
        if (attributes.isDirectory) {
            val directory = targetTree.create(targetParentId, name, true)
            created.add(directory)
            source.newDirectoryStream().use { children ->
                for (child in children) {
                    if (child.toAbsolutePath().normalize().parent !=
                        source.toAbsolutePath().normalize()
                    ) {
                        throw IOException()
                    }
                    exportEntry(child, directory.id, targetTree, created, depth + 1)
                }
            }
            return
        }
        if (!attributes.isRegularFile) throw IOException()

        CryptomatorFileSystemProvider.openMountedReader(source).use { reader ->
            val size = reader.size()
            val file = targetTree.create(targetParentId, name, false)
            created.add(file)
            targetTree.write(file.id, ReaderChannel(reader, size), size)
        }
    }

    private fun rollback(tree: LocalDocumentTree, created: List<LocalStore.Document>) {
        val thread = Thread.currentThread()
        var interrupted = Thread.interrupted()
        try {
            for (document in created.asReversed()) {
                if (Thread.interrupted()) interrupted = true
                try {
                    if (document.directory) {
                        tree.deleteEmptyDirectory(document.id)
                    } else {
                        tree.delete(document.id)
                    }
                } catch (_: Exception) {
                    if (Thread.interrupted()) interrupted = true
                }
            }
        } finally {
            if (Thread.interrupted()) interrupted = true
            if (interrupted) thread.interrupt()
        }
    }

    private fun sanitizedFailure(error: Exception): IOException =
        if (error is InterruptedIOException || error is InterruptedException ||
            error is CancellationException || Thread.currentThread().isInterrupted
        ) {
            cancelled()
        } else {
            IOException(FAILURE_MESSAGE)
        }

    @Throws(InterruptedIOException::class)
    private fun checkNotInterrupted() {
        if (Thread.currentThread().isInterrupted) throw cancelled()
    }

    private class ReaderChannel(
        private val reader: RemoteStore.Reader,
        private val size: Long
    ) : ReadableByteChannel {
        private var position = 0L
        private var open = true

        override fun read(destination: ByteBuffer): Int {
            if (!open) throw ClosedChannelException()
            if (Thread.currentThread().isInterrupted) throw cancelled()
            if (!destination.hasRemaining()) return 0
            if (position == size) return -1
            val count = minOf(
                destination.remaining().toLong(), RemoteStore.MAX_RANGE_BYTES.toLong(),
                size - position
            ).toInt()
            val bytes = ByteArray(count)
            try {
                reader.readFully(position, bytes, 0, count)
                destination.put(bytes, 0, count)
                position += count
                return count
            } finally {
                bytes.fill(0)
            }
        }

        override fun isOpen(): Boolean = open

        override fun close() {
            open = false
        }
    }

    private companion object {
        const val MAX_DIRECTORY_DEPTH = 256
        const val FAILURE_MESSAGE = "Unable to export the decrypted Solid Explorer selection."

        fun cancelled() = InterruptedIOException("Solid Explorer export cancelled.")

        @Throws(IOException::class)
        fun validateName(name: String) {
            if (name.isEmpty() || name == "." || name == ".." ||
                name.contains('/') || name.contains('\\') || name.contains('\u0000') ||
                name.any { Character.isISOControl(it) }
            ) {
                throw IOException()
            }
        }
    }
}
