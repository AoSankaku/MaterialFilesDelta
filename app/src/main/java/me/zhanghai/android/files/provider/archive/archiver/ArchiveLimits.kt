/*
 * Copyright (c) 2026 Material Files contributors.
 */

package me.zhanghai.android.files.provider.archive.archiver

import java.io.IOException

/** Resource limits for untrusted archive metadata and expanded contents. */
internal object ArchiveLimits {
    const val MAX_ENTRY_COUNT = 50_000
    const val MAX_INDEXED_PATH_COUNT = 100_000
    const val MAX_ENTRY_NAME_BYTES = 4 * 1024
    const val MAX_TOTAL_ENTRY_NAME_BYTES = 16 * 1024 * 1024
    const val MAX_PATH_DEPTH = 64
    const val MAX_ENTRY_EXPANDED_SIZE = 1024L * 1024 * 1024
    const val MAX_ARCHIVE_EXPANDED_SIZE = 8L * 1024 * 1024 * 1024
}

/** Applies archive-wide metadata limits before building the in-memory path index. */
internal class ArchiveMetadataBudget {
    private var entryCount = 0
    private var totalNameBytes = 0L
    private var totalExpandedSize = 0L

    @Throws(IOException::class)
    fun accept(name: String, declaredSize: Long?) {
        if (entryCount >= ArchiveLimits.MAX_ENTRY_COUNT) {
            throw IOException("Archive contains too many entries")
        }
        val nameBytes = name.toByteArray(Charsets.UTF_8).size
        if (nameBytes > ArchiveLimits.MAX_ENTRY_NAME_BYTES) {
            throw IOException("Archive entry name is too long")
        }
        totalNameBytes += nameBytes
        if (totalNameBytes > ArchiveLimits.MAX_TOTAL_ENTRY_NAME_BYTES) {
            throw IOException("Archive entry names exceed the metadata size limit")
        }
        if (name.count { it == '/' } + 1 > ArchiveLimits.MAX_PATH_DEPTH) {
            throw IOException("Archive entry path is too deep")
        }
        if (declaredSize != null) {
            if (declaredSize < 0 || declaredSize > ArchiveLimits.MAX_ENTRY_EXPANDED_SIZE) {
                throw IOException("Archive entry exceeds the maximum expanded size")
            }
            if (declaredSize > ArchiveLimits.MAX_ARCHIVE_EXPANDED_SIZE - totalExpandedSize) {
                throw IOException("Archive exceeds the maximum total expanded size")
            }
            totalExpandedSize += declaredSize
        }
        ++entryCount
    }
}
