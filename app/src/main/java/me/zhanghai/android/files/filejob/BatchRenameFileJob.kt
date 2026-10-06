/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filejob

import java.io.IOException
import java.io.InterruptedIOException
import java.util.UUID
import java8.nio.file.Files
import java8.nio.file.LinkOption
import java8.nio.file.NoSuchFileException
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.cryptomator.isCryptomatorPath
import me.zhanghai.android.files.provider.common.moveTo
import me.zhanghai.android.files.provider.common.readAttributes
import me.zhanghai.android.files.provider.content.resolver.Resolver
import me.zhanghai.android.files.provider.content.resolver.ResolverException
import me.zhanghai.android.files.provider.document.DocumentPath
import me.zhanghai.android.files.provider.document.resolver.DocumentResolver
import me.zhanghai.android.files.util.asFileNameOrNull

class BatchRenameFileJob(
    private val paths: List<Path>,
    private val newNames: List<String>,
    private val confirmationOverride: (() -> Boolean)? = null
) : FileJob() {
    override fun run() {
        require(paths.size == newNames.size) { "Mismatched rename names" }
        require(paths.map { it.parent }.distinct().size <= 1) { "Batch rename requires sibling files" }
        require(newNames.all { it.asFileNameOrNull() != null && it != "." && it != ".." }) {
            "Invalid rename name"
        }
        if (paths.any { it.fileSystem.isReadOnly || it.isCryptomatorPath }) {
            throw IOException("Cannot rename files in a read-only file system")
        }
        val renames = paths.zip(newNames).map { (path, name) -> path to path.resolveSibling(name) }
        val temporaries = paths.associateWith {
            it.resolveSibling(".materialfiles-rename-${UUID.randomUUID()}")
        }
        if (!confirmRawVaultMutation(paths + renames.map { it.second } + temporaries.values,
                confirmationOverride)) return
        while (true) {
            try {
                performBatchRename(renames, ::pathExists, temporaries::getValue, ::moveFile,
                    { if (Thread.currentThread().isInterrupted) throw InterruptedIOException() },
                    { source, target -> Files.isSameFile(source, target) })
                return
            } catch (exception: InterruptedIOException) {
                throw exception
            } catch (exception: IOException) {
                if (!retryBatchRename(exception)) return
            }
        }
    }

    private fun moveFile(source: Path, target: Path): Path {
        if (source is DocumentPath) {
            // SAF may normalize a requested name. Track the returned document rather than guessing.
            return try {
                val uri = DocumentResolver.rename(source, target.fileName.toString())
                val actualName = Resolver.getDisplayName(uri)
                    ?: throw IOException("The renamed document has no display name: $uri")
                if (actualName.asFileNameOrNull() == null || actualName == "." || actualName == "..") {
                    throw IOException("The renamed document has an invalid display name: $uri")
                }
                source.resolveSibling(actualName)
            } catch (exception: ResolverException) {
                throw exception.toFileSystemException(source.toString(), target.toString())
            }
        }
        source.moveTo(target, LinkOption.NOFOLLOW_LINKS)
        if (!pathExists(target)) throw IOException("Renamed file could not be found: $target")
        return target
    }

    private fun pathExists(path: Path): Boolean = try {
        path.readAttributes(BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        true
    } catch (_: NoSuchFileException) {
        false
    }
}
