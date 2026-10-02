package me.zhanghai.android.files.cryptomator

import java.io.IOException
import java8.nio.file.Files
import java8.nio.file.LinkOption
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.provider.linux.LinuxPath
import me.zhanghai.android.files.provider.linux.syscall.Syscall
import me.zhanghai.android.files.provider.linux.syscall.SyscallException

/** Metadata checks only; file contents are always read through the scoped SAF grant. */
internal object SourcePathChecks {
    @JvmStatic
    @Throws(IOException::class)
    fun requireDocument(path: Path, directory: Boolean) {
        requireUnaliased(path)
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (attributes.isDirectory != directory || (!directory && !attributes.isRegularFile)) {
            throw IOException("The source provider returned an unexpected file type.")
        }
    }

    @JvmStatic
    @Throws(IOException::class)
    fun requireUnaliased(path: Path) {
        if (Thread.currentThread().isInterrupted) throw IOException("Source access cancelled.")
        val expected = path.toAbsolutePath().normalize()
        val attributes = Files.readAttributes(expected, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (attributes.isSymbolicLink || (!attributes.isDirectory && !attributes.isRegularFile)) {
            throw IOException("Source symlinks and special files cannot be converted.")
        }
        val actual = if (expected is LinuxPath) {
            try {
                expected.fileSystem.getPath(Syscall.realpath(expected.toByteString()))
            } catch (e: SyscallException) {
                throw e.toFileSystemException(expected.toString())
            }
        } else expected.toRealPath()
        if (actual != expected) throw IOException("A source path contains a symbolic link or alias.")
        if (Thread.currentThread().isInterrupted) throw IOException("Source access cancelled.")
    }
}
