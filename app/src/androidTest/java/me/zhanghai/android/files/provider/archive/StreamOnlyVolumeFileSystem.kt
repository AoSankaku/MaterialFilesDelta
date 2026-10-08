package me.zhanghai.android.files.provider.archive

import java8.nio.channels.SeekableByteChannel
import java8.nio.file.AccessMode
import java8.nio.file.CopyOption
import java8.nio.file.DirectoryStream
import java8.nio.file.FileStore
import java8.nio.file.FileSystem
import java8.nio.file.LinkOption
import java8.nio.file.OpenOption
import java8.nio.file.Path
import java8.nio.file.PathMatcher
import java8.nio.file.WatchService
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.attribute.FileAttribute
import java8.nio.file.attribute.FileAttributeView
import java8.nio.file.attribute.UserPrincipalLookupService
import java8.nio.file.spi.FileSystemProvider
import me.zhanghai.android.files.provider.common.newInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.net.URI

/** A fixture adapter that forces the same stream fallback used by non-seekable providers. */
internal class StreamOnlyVolumeFileSystem : FileSystem() {
    var openStreams = 0
        private set
    var maxOpenStreams = 0
        private set

    fun wrap(path: Path): Path = VolumePath(path)

    private inner class VolumePath(val delegate: Path) : Path by delegate {
        override fun getFileSystem(): FileSystem = this@StreamOnlyVolumeFileSystem
    }

    private val provider = object : FileSystemProvider() {
        override fun getScheme(): String = "stream-volume-test"
        override fun newInputStream(path: Path, vararg options: OpenOption): InputStream {
            val input = (path as VolumePath).delegate.newInputStream(*options)
            ++openStreams
            maxOpenStreams = maxOf(maxOpenStreams, openStreams)
            return object : FilterInputStream(input) {
                private var closed = false
                override fun close() {
                    if (closed) return
                    closed = true
                    try {
                        super.close()
                    } finally {
                        --openStreams
                    }
                }
            }
        }

        override fun newByteChannel(path: Path, options: Set<OpenOption>, vararg attrs: FileAttribute<*>): SeekableByteChannel = unsupported()
        override fun newFileSystem(uri: URI, env: Map<String, *>): FileSystem = unsupported()
        override fun getFileSystem(uri: URI): FileSystem = unsupported()
        override fun getPath(uri: URI): Path = unsupported()
        override fun newDirectoryStream(dir: Path, filter: DirectoryStream.Filter<in Path>): DirectoryStream<Path> = unsupported()
        override fun createDirectory(dir: Path, vararg attrs: FileAttribute<*>): Unit = unsupported()
        override fun delete(path: Path): Unit = unsupported()
        override fun copy(source: Path, target: Path, vararg options: CopyOption): Unit = unsupported()
        override fun move(source: Path, target: Path, vararg options: CopyOption): Unit = unsupported()
        override fun isSameFile(path: Path, path2: Path): Boolean = unsupported()
        override fun isHidden(path: Path): Boolean = unsupported()
        override fun getFileStore(path: Path): FileStore = unsupported()
        override fun checkAccess(path: Path, vararg modes: AccessMode): Unit = unsupported()
        override fun <V : FileAttributeView> getFileAttributeView(path: Path, type: Class<V>, vararg options: LinkOption): V? = unsupported()
        override fun <A : BasicFileAttributes> readAttributes(path: Path, type: Class<A>, vararg options: LinkOption): A = unsupported()
        override fun readAttributes(path: Path, attributes: String, vararg options: LinkOption): Map<String, Any> = unsupported()
        override fun setAttribute(path: Path, attribute: String, value: Any, vararg options: LinkOption): Unit = unsupported()
    }

    override fun provider(): FileSystemProvider = provider
    override fun close() {}
    override fun isOpen(): Boolean = true
    override fun isReadOnly(): Boolean = true
    override fun getSeparator(): String = "/"
    override fun getRootDirectories(): Iterable<Path> = emptyList()
    override fun getFileStores(): Iterable<FileStore> = emptyList()
    override fun supportedFileAttributeViews(): Set<String> = emptySet()
    override fun getPath(first: String, vararg more: String): Path = unsupported()
    override fun getPathMatcher(syntaxAndPattern: String): PathMatcher = unsupported()
    override fun getUserPrincipalLookupService(): UserPrincipalLookupService = unsupported()
    override fun newWatchService(): WatchService = unsupported()

    private fun unsupported(): Nothing = throw UnsupportedOperationException("Stream-only test volume")
}
