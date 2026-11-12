/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.image

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java8.nio.file.Path
import java8.nio.file.Paths
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.provider.archive.archiver.ExpandedSizeLimitedInputStream
import me.zhanghai.android.files.provider.archive.isArchivePath
import me.zhanghai.android.files.cryptomator.isCryptomatorContentPath
import me.zhanghai.android.files.provider.common.newInputStream

internal class ImageViewerFileCache(
    private val cacheDirectory: File,
    private val maxCachedArchiveEntrySize: Long = MAX_CACHED_ARCHIVE_ENTRY_SIZE,
    private val openArchiveInputStream: (Path) -> InputStream = { it.newInputStream() }
) {
    constructor(context: Context) : this(File(context.cacheDir, DIRECTORY_NAME))

    private val mutex = Mutex()
    private val cachedPaths = mutableMapOf<Path, Path>()

    suspend fun resolve(path: Path): Path {
        if (path.isCryptomatorContentPath) {
            throw IOException("Vault files cannot be written to the image cache")
        }
        if (!path.isArchivePath) {
            return path
        }
        return withContext(Dispatchers.IO) {
            try {
                mutex.withLock {
                    cachedPaths[path] ?: runInterruptible {
                        copyArchivePath(path)
                    }.also { cachedPaths[path] = it }
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                throw e
            }
        }
    }

    private fun copyArchivePath(path: Path): Path {
        val sourceKey = sha256(path.toUri().toString())
        val sourceDirectory = File(cacheDirectory, sourceKey)
        if (!sourceDirectory.mkdirs() && !sourceDirectory.isDirectory) {
            throw IOException("Unable to create image cache directory: $sourceDirectory")
        }
        val target = File(sourceDirectory, path.fileName?.toString() ?: sourceKey)
        val temporary = File.createTempFile(".image-", ".tmp", sourceDirectory)
        try {
            openArchiveInputStream(path).use { input ->
                // The outer use owns the native archive stream. Closing both the wrapper and
                // input can free the same native decoder twice.
                val boundedInput = ExpandedSizeLimitedInputStream(input, maxCachedArchiveEntrySize)
                temporary.outputStream().use { output -> boundedInput.copyTo(output) }
            }
            try {
                // POSIX rename replaces an existing target atomically without a delete-then-rename
                // gap, so concurrent viewers can keep reading the same cache path.
                Os.rename(temporary.absolutePath, target.absolutePath)
            } catch (e: ErrnoException) {
                throw IOException(e)
            }
            // Use the decoded path: File.toURI() can leave Unicode unescaped, while the provider's
            // URI decoder requires ASCII. Avoid toASCIIString(), which normalizes Unicode names.
            return Paths.get(target.toURI().path)
        } finally {
            if (temporary.exists()) {
                temporary.delete()
            }
        }
    }

    private fun sha256(value: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        val digits = "0123456789abcdef"
        return buildString(bytes.size * 2) {
            for (byte in bytes) {
                val value = byte.toInt() and 0xff
                append(digits[value ushr 4])
                append(digits[value and 0x0f])
            }
        }
    }

    companion object {
        private const val DIRECTORY_NAME = "image_viewer"
        private const val MAX_CACHED_ARCHIVE_ENTRY_SIZE = 256L * 1024 * 1024
    }
}
