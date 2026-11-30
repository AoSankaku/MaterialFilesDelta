package me.zhanghai.android.files.cryptomator

import android.content.Context
import android.os.Build
import java8.nio.file.LinkOption
import java8.nio.file.NoSuchFileException
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.R
import me.zhanghai.android.files.filelist.FileListActivity
import me.zhanghai.android.files.provider.common.readAttributes
import me.zhanghai.android.files.provider.linux.LinuxPath
import me.zhanghai.android.files.provider.linux.syscall.Syscall
import me.zhanghai.android.files.provider.linux.syscall.SyscallException
import me.zhanghai.android.files.util.showToast
import java.io.IOException

/** Detection is only a routing hint. VaultSession authenticates all metadata before use. */
object CryptomatorVault {
    private val markers = listOf("vault.cryptomator", "masterkey.cryptomator")

    fun isVaultRoot(path: Path): Boolean = isVaultRootWithAttributes(path, null)

    internal fun isVaultRoot(path: Path, attributes: BasicFileAttributes): Boolean =
        isVaultRootWithAttributes(path, attributes)

    /** A failed metadata request is inconclusive and must not become a cached negative result. */
    internal fun probeVaultRoot(path: Path, attributes: BasicFileAttributes?): Boolean? {
        var definitive = true
        val isRoot = isVaultRootWithAttributes(path, attributes) { error ->
            if (error !is NoSuchFileException) definitive = false
        }
        return if (isRoot || definitive) isRoot else null
    }

    private fun isVaultRootWithAttributes(
        path: Path, knownAttributes: BasicFileAttributes?, onError: ((Exception) -> Unit)? = null
    ): Boolean {
        if (path.isCryptomatorPath && !path.isSolidExplorerPath) return false
        try {
            val attributes = knownAttributes ?: path.readAttributes(
                BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
            )
            if (attributes.isSymbolicLink) {
                val target = resolveRealPath(path)
                return target != path && isVaultRootWithAttributes(target, null, onError)
            }
            if (!attributes.isDirectory) return false
            fun hasMarker(name: String): Boolean = try {
                path.resolve(name).readAttributes(
                    BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
                ).isRegularFile
            } catch (error: IOException) {
                onError?.invoke(error)
                false
            }
            return if (path.isSolidExplorerPath) markers.all(::hasMarker) else markers.any(::hasMarker)
        } catch (error: IOException) {
            onError?.invoke(error)
            return false
        } catch (error: UnsupportedOperationException) {
            onError?.invoke(error)
            return false
        } catch (error: SecurityException) {
            onError?.invoke(error)
            return false
        }
    }

    /** Prevent shortcuts and manually entered ciphertext subpaths from opening the raw tree. */
    fun findContainingVault(path: Path): Path? = findContainingVault(path) { isVaultRoot(it) }

    internal fun findContainingVault(path: Path, isVaultRoot: (Path) -> Boolean): Path? {
        if (path.isCryptomatorPath) return null
        val resolved = try {
            resolveRealPath(path)
        } catch (_: IOException) {
            path
        } catch (_: UnsupportedOperationException) {
            path
        } catch (_: SecurityException) {
            path
        }
        var candidate: Path? = resolved
        while (candidate != null) {
            if (isVaultRoot(candidate)) return candidate
            candidate = candidate.parent
        }
        return null
    }

    // LinuxPath.toRealPath() is not implemented. Use the existing byte-preserving syscall.
    internal fun resolveRealPath(path: Path): Path {
        if (path !is LinuxPath) return path.toRealPath()
        try {
            val absolute = path.toAbsolutePath() as LinuxPath
            return path.fileSystem.getPath(Syscall.realpath(absolute.toByteString()))
        } catch (e: SyscallException) {
            throw e.toFileSystemException(path.toString())
        }
    }

    fun open(context: Context, path: Path) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            context.showToast(R.string.cryptomator_requires_android_8)
            return
        }
        context.startActivity(FileListActivity.createViewIntent(findContainingVault(path) ?: path))
    }
}
