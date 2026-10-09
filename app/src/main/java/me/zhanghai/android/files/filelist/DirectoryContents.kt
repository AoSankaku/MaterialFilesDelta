/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import androidx.annotation.WorkerThread
import me.zhanghai.android.files.cryptomator.CryptomatorVault
import java.io.InterruptedIOException
import java8.nio.file.FileVisitResult
import java8.nio.file.Files
import java8.nio.file.Path
import java8.nio.file.SimpleFileVisitor
import java8.nio.file.attribute.BasicFileAttributes

/** Recursive file totals and the number of immediate child directories. */
data class DirectoryContents(val fileCount: Long, val size: Long, val directoryCount: Long = 0)

@WorkerThread
fun Path.readDirectoryContents(): DirectoryContents {
    checkNotInterrupted()
    if (CryptomatorVault.findContainingVault(this) != null) return DirectoryContents(0, 0)

    var fileCount = 0L
    var size = 0L
    var directoryCount = 0L
    val visitor = object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
            checkNotInterrupted()
            if (dir.parent == this@readDirectoryContents) directoryCount++
            return if (CryptomatorVault.isVaultRoot(dir)) FileVisitResult.SKIP_SUBTREE
                else FileVisitResult.CONTINUE
        }

        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            checkNotInterrupted()
            fileCount++
            size += attrs.size()
            return FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult {
            checkNotInterrupted()
            return super.visitFileFailed(file, exc)
        }

        override fun postVisitDirectory(dir: Path, exc: java.io.IOException?): FileVisitResult {
            checkNotInterrupted()
            return super.postVisitDirectory(dir, exc)
        }
    }
    Files.newDirectoryStream(this).use { directoryStream ->
        for (child in directoryStream) {
            checkNotInterrupted()
            if (CryptomatorVault.isVaultRoot(child)) {
                directoryCount++
            } else {
                Files.walkFileTree(child, visitor)
            }
        }
    }
    checkNotInterrupted()
    return DirectoryContents(fileCount, size, directoryCount)
}

private fun checkNotInterrupted() {
    if (Thread.currentThread().isInterrupted) {
        throw InterruptedIOException("Directory contents calculation was interrupted")
    }
}
