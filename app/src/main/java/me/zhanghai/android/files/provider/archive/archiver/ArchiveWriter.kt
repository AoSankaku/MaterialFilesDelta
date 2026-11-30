/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.archive.archiver

import android.os.Build
import java8.nio.channels.SeekableByteChannel
import java8.nio.file.LinkOption
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.files.provider.common.PosixFileAttributes
import me.zhanghai.android.files.provider.common.PosixFileMode
import me.zhanghai.android.files.provider.common.PosixFileType
import me.zhanghai.android.files.provider.common.copyTo
import me.zhanghai.android.files.provider.common.newInputStream
import me.zhanghai.android.files.provider.common.posixFileType
import me.zhanghai.android.files.provider.common.lastModifiedTimeOrNull
import me.zhanghai.android.files.provider.common.readAttributes
import me.zhanghai.android.files.provider.common.readSymbolicLinkByteString
import java.io.Closeable
import java.io.IOException
import java.util.Date

class ArchiveWriter @Throws(IOException::class) constructor(
    channel: SeekableByteChannel,
    format: Int,
    filter: Int,
    password: String?,
    compressionLevel: Int = DEFAULT_COMPRESSION_LEVEL
) : Closeable {
    private val archive: Closeable
    private val writeArchive: WriteArchive?
    private val sevenZArchive: SevenZArchiveWriter?

    init {
        require(compressionLevel in MIN_COMPRESSION_LEVEL..MAX_COMPRESSION_LEVEL)
        if (format == Archive.FORMAT_7ZIP) {
            require(filter == Archive.FILTER_NONE)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                throw UnsupportedOperationException(
                    "7z archive creation requires Android 8.0 or newer"
                )
            }
            val sevenZArchive = SevenZArchiveWriter(channel, password, compressionLevel)
            this.sevenZArchive = sevenZArchive
            writeArchive = null
            archive = sevenZArchive
        } else {
            val writeArchive = WriteArchive(channel, format, filter, password, compressionLevel)
            this.writeArchive = writeArchive
            sevenZArchive = null
            archive = writeArchive
        }
    }

    @Throws(IOException::class)
    fun write(
        file: Path,
        entryName: Path,
        intervalMillis: Long,
        listener: ((Long) -> Unit)?,
        fileAttributes: BasicFileAttributes? = null
    ) {
        val name = entryName.toString()
        val lastAccessTime = null
        val creationTime = null
        val attributes = fileAttributes ?: file.readAttributes(
            BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
        )
        val lastModifiedTime = attributes.lastModifiedTimeOrNull
        val type = attributes.posixFileType
        val size = attributes.size()
        val posixAttributes = attributes as? PosixFileAttributes
        val owner = posixAttributes?.owner()
        val group = posixAttributes?.group()
        val mode = posixAttributes?.mode() ?: when {
            attributes.isDirectory -> PosixFileMode.DIRECTORY_DEFAULT
            attributes.isSymbolicLink -> PosixFileMode.SYMBOLIC_LINK_DEFAULT
            else -> PosixFileMode.FILE_DEFAULT
        }
        val sevenZArchive = sevenZArchive
        if (sevenZArchive != null) {
            if (type == PosixFileType.SYMBOLIC_LINK) {
                throw IOException("Symbolic links are not supported in 7z archives")
            }
            if (type != PosixFileType.DIRECTORY && type != PosixFileType.REGULAR_FILE) {
                throw IOException("Unsupported file type for 7z archive: $type")
            }
            val inputStream = if (type == PosixFileType.REGULAR_FILE) {
                file.newInputStream(LinkOption.NOFOLLOW_LINKS)
            } else {
                null
            }
            sevenZArchive.writeEntry(
                name,
                lastModifiedTime?.let { Date(it.toMillis()) },
                type == PosixFileType.DIRECTORY,
                size,
                inputStream,
                intervalMillis,
                listener
            )
            return
        }
        val symbolicLinkTarget = if (attributes.isSymbolicLink) {
            file.readSymbolicLinkByteString().toString()
        } else {
            null
        }
        val writeArchive = checkNotNull(writeArchive)
        writeArchive.Entry(
            name, lastModifiedTime, lastAccessTime, creationTime, type, size, owner, group, mode,
            symbolicLinkTarget
        ).use { writeArchive.writeEntry(it) }
        if (type == PosixFileType.REGULAR_FILE) {
            file.newInputStream(LinkOption.NOFOLLOW_LINKS).use { inputStream ->
                inputStream.copyTo(writeArchive.newDataOutputStream(), intervalMillis, listener)
            }
        } else {
            listener?.invoke(attributes.size())
        }
    }

    @Throws(IOException::class)
    override fun close() {
        archive.close()
    }

    companion object {
        const val MIN_COMPRESSION_LEVEL = 0
        const val MAX_COMPRESSION_LEVEL = 9
        const val DEFAULT_COMPRESSION_LEVEL = 6
    }
}
