/*
 * Copyright (c) 2020 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.archive

import java.nio.charset.Charset
import java8.nio.file.Path
import java8.nio.file.ProviderMismatchException

fun Path.archiveAddPassword(password: String) {
    this as? ArchivePath ?: throw ProviderMismatchException(toString())
    fileSystem.addPassword(password)
}

val Path.archiveFile: Path
    get() {
        this as? ArchivePath ?: throw ProviderMismatchException(toString())
        return fileSystem.archiveFile
    }

/** The legacy name encoding selected for this archive, or null for the configured default. */
internal val Path.archiveFileNameCharset: Charset?
    get() {
        this as? ArchivePath ?: throw ProviderMismatchException(toString())
        return fileSystem.fileNameEncoding
    }

/** Whether the user has resolved the suggested filename encoding for this archive. */
internal val Path.archiveHasNameEncodingDecision: Boolean
    get() {
        this as? ArchivePath ?: throw ProviderMismatchException(toString())
        return fileSystem.hasFileNameEncodingDecision
    }

/** Applies an encoding suggestion or records that the configured encoding should be kept. */
internal fun Path.archiveResolveNameEncoding(charsetName: String?) {
    this as? ArchivePath ?: throw ProviderMismatchException(toString())
    fileSystem.resolveFileNameEncoding(charsetName)
}

val Path.archiveNameEncodingState: ArchiveNameEncodingState
    get() {
        this as? ArchivePath ?: throw ProviderMismatchException(toString())
        return fileSystem.nameEncodingState
    }

fun Path.archiveApplyNameEncoding(
    policy: ArchiveNameEncodingPolicy
): ArchiveNameEncodingChange {
    this as? ArchivePath ?: throw ProviderMismatchException(toString())
    return fileSystem.applyFileNameEncodingPolicy(policy)
}

fun Path.archiveTryApplyNameEncoding(
    policy: ArchiveNameEncodingPolicy,
    expectedRevision: Long
): ArchiveNameEncodingChange? {
    this as? ArchivePath ?: throw ProviderMismatchException(toString())
    return fileSystem.tryApplyFileNameEncodingPolicy(policy, expectedRevision)
}

/** Returns whether this path belongs to an archive or one of its nested archives. */
internal fun Path.belongsToArchive(archiveRoot: Path): Boolean {
    var current = this
    val visited = mutableSetOf<Path>()
    while (current is ArchivePath && visited.add(current)) {
        val fileSystem = current.fileSystem
        if (fileSystem.rootDirectory == archiveRoot) return true
        current = fileSystem.archiveFile
    }
    return false
}

fun Path.archiveRefresh() {
    this as? ArchivePath ?: throw ProviderMismatchException(toString())
    fileSystem.refresh()
}

fun Path.createArchiveRootPath(): Path =
    ArchiveFileSystemProvider.getOrNewFileSystem(this).rootDirectory

/** Rebase an archive entry, including entries inside nested archives, onto a renamed source. */
internal fun Path.replaceArchiveSource(source: Path, replacement: Path): Path {
    if (this == source) return replacement
    if (this !is ArchivePath) return this
    val oldArchive = fileSystem.archiveFile
    val newArchive = oldArchive.replaceArchiveSource(source, replacement)
    if (oldArchive == newArchive) return this
    val newFileSystem = ArchiveFileSystemProvider.getOrNewFileSystem(newArchive)
    return newFileSystem.getPath(toString())
}

/** Prepare each affected archive once on IO before publishing rebased paths to the UI. */
internal fun prepareArchiveSourceReplacement(
    paths: Collection<Path>, source: Path, replacement: Path
): ArchiveSourceReplacement {
    val mappedPaths = paths.associateWith { it.replaceArchiveSource(source, replacement) }
    val prepared = mutableSetOf<ArchiveFileSystem>()
    fun prepare(path: Path) {
        if (path !is ArchivePath || !prepared.add(path.fileSystem)) return
        prepare(path.archiveFile)
        val mapped = mappedPaths[path] ?: path.replaceArchiveSource(source, replacement)
        if (mapped == path) return
        val target = (mapped as ArchivePath).fileSystem
        path.fileSystem.copyPasswordsTo(target)
        path.fileSystem.copyFileNameEncodingTo(target)
        // Discard indexes left by an earlier download using the same final filename.
        target.refresh()
    }
    paths.forEach(::prepare)
    return ArchiveSourceReplacement(source, replacement, mappedPaths)
}

/** Strongly retain prepared filesystems and their passwords through UI publication. */
internal class ArchiveSourceReplacement(
    val source: Path,
    val replacement: Path,
    private val paths: Map<Path, Path>
) {
    fun map(path: Path): Path = paths[path] ?: path.replaceArchiveSource(source, replacement)
}
