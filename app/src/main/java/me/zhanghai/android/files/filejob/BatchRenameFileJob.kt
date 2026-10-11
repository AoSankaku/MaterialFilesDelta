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
import me.zhanghai.android.files.provider.common.FileChangeNotifications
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
        val temporaryPaths = temporaries.values.toSet()
        if (!confirmRawVaultMutation(paths + renames.map { it.second } + temporaries.values,
                confirmationOverride)) return
        val initiallyExistingSources = paths.distinct()
            .filterTo(mutableSetOf()) { pathExistsOrNull(it) == true }
        val movedTargets = mutableListOf<Pair<Path, Boolean>>()
        var succeeded = false
        var recoveryFailed = false
        try {
            FileChangeNotifications.withoutNotifications {
                while (true) {
                    try {
                        performBatchRename(renames, ::pathExists, temporaries::getValue,
                            { source, target ->
                                moveFile(source, target, temporaryPaths, movedTargets)
                            },
                            { if (Thread.currentThread().isInterrupted) throw InterruptedIOException() },
                            { source, target -> Files.isSameFile(source, target) })
                        succeeded = true
                        break
                    } catch (exception: InterruptedIOException) {
                        throw exception
                    } catch (exception: IOException) {
                        if (exception is BatchRenameRecoveryException) recoveryFailed = true
                        if (!retryBatchRename(exception)) break
                    }
                }
            }
        } finally {
            // Only publish final path states. Intermediate rename staging names must not look
            // like deleted directories to panes that happen to be viewing them.
            initiallyExistingSources.forEach { source ->
                if (pathExistsOrNull(source) == false) FileChangeNotifications.removed(source)
            }
            if (succeeded || recoveryFailed) {
                batchRenameTargetsToNotify(movedTargets).forEach { target ->
                    if (pathExistsOrNull(target) == true) FileChangeNotifications.changed(target)
                }
            }
        }
    }

    private fun moveFile(
        source: Path,
        target: Path,
        temporaryPaths: Set<Path>,
        movedTargets: MutableList<Pair<Path, Boolean>>
    ): Path {
        val isTemporary = target in temporaryPaths
        if (source is DocumentPath) {
            // SAF may normalize a requested name. Track the returned document rather than guessing.
            return try {
                movedTargets += target to isTemporary
                val uri = DocumentResolver.rename(source, target.fileName.toString())
                val actualName = Resolver.getDisplayName(uri)
                    ?: throw IOException("The renamed document has no display name: $uri")
                if (actualName.asFileNameOrNull() == null || actualName == "." || actualName == "..") {
                    throw IOException("The renamed document has an invalid display name: $uri")
                }
                source.resolveSibling(actualName).also {
                    movedTargets[movedTargets.lastIndex] = it to isTemporary
                }
            } catch (exception: ResolverException) {
                throw exception.toFileSystemException(source.toString(), target.toString())
            }
        }
        movedTargets += target to isTemporary
        source.moveTo(target, LinkOption.NOFOLLOW_LINKS)
        if (!pathExists(target)) throw IOException("Renamed file could not be found: $target")
        return target
    }

    private fun pathExistsOrNull(path: Path): Boolean? = try {
        pathExists(path)
    } catch (_: Exception) {
        null
    }

    private fun pathExists(path: Path): Boolean = try {
        path.readAttributes(BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        true
    } catch (_: NoSuchFileException) {
        false
    }
}
