package me.zhanghai.android.files.filejob

import java.io.IOException
import java8.nio.file.LinkOption
import java8.nio.file.NoSuchFileException
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.provider.common.readAttributes

/** Reject paths that would let an archive write outside its selected destination. */
@Throws(IOException::class)
internal fun validateArchiveExtractionTarget(
    root: Path,
    destination: Path,
    isSymbolicLink: (Path) -> Boolean = ::isExistingSymbolicLink
) {
    val anchor = root.toAbsolutePath().normalize()
    val resolved = destination.toAbsolutePath().normalize()
    if (!resolved.startsWith(anchor)) throw IOException("Archive entry escapes extraction folder")
    var current: Path? = resolved
    while (current != null && current.startsWith(anchor)) {
        if (isSymbolicLink(current)) throw IOException("Archive destination contains a symbolic link")
        current = current.parent
    }
    if (isSymbolicLink(anchor)) throw IOException("Archive destination contains a symbolic link")
}

private fun isExistingSymbolicLink(path: Path): Boolean =
    try {
        path.readAttributes(BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS).isSymbolicLink
    } catch (_: NoSuchFileException) {
        // The extraction operation will create this path later.
        false
    }
