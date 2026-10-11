/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import androidx.annotation.WorkerThread
import me.zhanghai.android.files.cryptomator.CryptomatorVault
import me.zhanghai.android.files.cryptomator.isCryptomatorPath
import java.io.IOException
import java.io.InterruptedIOException
import java.util.ArrayDeque
import java.util.LinkedHashMap
import java8.nio.file.DirectoryIteratorException
import java8.nio.file.DirectoryStream
import java8.nio.file.Files
import java8.nio.file.LinkOption
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.provider.common.readAttributes

/** Recursive file totals and the number of immediate child directories. */
data class DirectoryContents(val fileCount: Long, val size: Long, val directoryCount: Long = 0)

@WorkerThread
fun Path.readDirectoryContents(): DirectoryContents = DirectoryContentsReader().read(this)

/** Shares bounded vault-detection results across one or more directory-content reads. */
internal class DirectoryContentsReader {
    private val vaultRootCache = LinkedHashMap<Path, Boolean>(16, 0.75f, true)

    @WorkerThread
    fun read(path: Path): DirectoryContents {
        checkNotInterrupted()
        if (findContainingVault(path) != null) return DirectoryContents(0, 0)

        var fileCount = 0L
        var size = 0L
        var directoryCount = 0L
        val stack = ArrayDeque<DirectoryFrame>()
        var failure: Throwable? = null
        try {
            openDirectory(path, stack)
            while (stack.isNotEmpty()) {
                checkNotInterrupted()
                val frame = stack.peekLast()
                val child = nextPath(frame)
                if (child == null) {
                    stack.removeLast().stream.close()
                    continue
                }

                checkNotInterrupted()
                val attributes = child.readAttributes(
                    BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
                )
                checkNotInterrupted()
                val isImmediateChild = frame.path == path
                if (attributes.isDirectory) {
                    if (isImmediateChild) directoryCount++
                    if (!isVaultRoot(child, attributes)) {
                        openDirectory(child, stack)
                    }
                } else if (isImmediateChild && attributes.isSymbolicLink &&
                    isVaultRoot(child, attributes)
                ) {
                    // Preserve the count for a direct symlink alias to a vault root.
                    directoryCount++
                } else {
                    fileCount++
                    size += attributes.size()
                }
            }
        } catch (exception: Throwable) {
            failure = exception
            throw exception
        } finally {
            var closeFailure: Throwable? = null
            while (stack.isNotEmpty()) {
                try {
                    stack.removeLast().stream.close()
                } catch (exception: Throwable) {
                    if (failure != null) {
                        if (failure !== exception) failure.addSuppressed(exception)
                    } else if (closeFailure == null) {
                        closeFailure = exception
                    } else if (closeFailure !== exception) {
                        closeFailure.addSuppressed(exception)
                    }
                }
            }
            if (failure == null) closeFailure?.let { throw it }
        }
        checkNotInterrupted()
        return DirectoryContents(fileCount, size, directoryCount)
    }

    private fun openDirectory(path: Path, stack: ArrayDeque<DirectoryFrame>) {
        checkNotInterrupted()
        val stream = Files.newDirectoryStream(path)
        stack.addLast(DirectoryFrame(path, stream))
        checkNotInterrupted()
    }

    private fun nextPath(frame: DirectoryFrame): Path? {
        checkNotInterrupted()
        return try {
            if (!frame.iterator.hasNext()) {
                checkNotInterrupted()
                null
            } else {
                checkNotInterrupted()
                frame.iterator.next().also { checkNotInterrupted() }
            }
        } catch (exception: DirectoryIteratorException) {
            throw exception.cause ?: exception
        }
    }

    private fun findContainingVault(path: Path): Path? =
        CryptomatorVault.findContainingVault(path) { isVaultRoot(it) }

    private fun isVaultRoot(path: Path, knownAttributes: BasicFileAttributes? = null): Boolean {
        if (path.isCryptomatorPath) return false
        vaultRootCache[path]?.let { return it }

        val attributes = knownAttributes ?: try {
            path.readAttributes(BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: IOException) {
            return false
        } catch (_: UnsupportedOperationException) {
            return false
        } catch (_: SecurityException) {
            return false
        }
        // Avoid filling the bounded cache with the common case of ordinary files.
        if (!attributes.isDirectory && !attributes.isSymbolicLink) return false

        val isVaultRoot = CryptomatorVault.isVaultRoot(path, attributes)
        vaultRootCache[path] = isVaultRoot
        if (vaultRootCache.size > MAX_CACHED_VAULT_ROOTS) {
            val eldest = vaultRootCache.entries.iterator()
            eldest.next()
            eldest.remove()
        }
        return isVaultRoot
    }

    private companion object {
        const val MAX_CACHED_VAULT_ROOTS = 512
    }

    private class DirectoryFrame(val path: Path, val stream: DirectoryStream<Path>) {
        val iterator: Iterator<Path> by lazy { stream.iterator() }
    }
}

private fun checkNotInterrupted() {
    if (Thread.currentThread().isInterrupted) {
        throw InterruptedIOException("Directory contents calculation was interrupted")
    }
}
