/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import java.time.Instant
import java.util.TreeMap
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.provider.webdav.StrongEntityTag
import me.zhanghai.android.files.provider.webdav.strongEntityTag

/** A reusable file digest is tied to all available stable file metadata. */
data class SyncCachedDigest(
    val size: Long,
    val modifiedTime: String,
    val fileKey: String?,
    val digest: String,
    val strongEntityTag: String? = null
) {
    fun isValid(): Boolean = try {
        size >= 0 && isValidModifiedTime(modifiedTime, strongEntityTag != null) &&
            DIGEST_PATTERN.matches(digest) &&
            (strongEntityTag == null || StrongEntityTag.parse(strongEntityTag)?.rawValue == strongEntityTag)
    } catch (_: Exception) {
        false
    }

    fun matches(
        size: Long,
        modifiedTime: String,
        fileKey: String?,
        strongEntityTag: String? = null
    ): Boolean {
        if (this.strongEntityTag != null || strongEntityTag != null) {
            return this.size == size && this.fileKey == fileKey &&
                this.strongEntityTag != null && this.strongEntityTag == strongEntityTag
        }
        return this.size == size && this.modifiedTime == modifiedTime && this.fileKey == fileKey
    }

    companion object {
        private val DIGEST_PATTERN = Regex("[0-9a-f]{64}")

        fun create(attributes: BasicFileAttributes, digest: String): SyncCachedDigest? {
            val modified = attributes.lastModifiedTime()
            val strongEntityTag = attributes.strongEntityTag?.rawValue
            if (modified.toMillis() <= 0 && strongEntityTag == null) return null
            if (!DIGEST_PATTERN.matches(digest)) return null
            return SyncCachedDigest(
                attributes.size(), modified.toString(), attributes.fileKey()?.toString(), digest,
                strongEntityTag
            )
        }

        private fun isValidModifiedTime(value: String, hasStrongEntityTag: Boolean): Boolean = try {
            val instant = Instant.parse(value)
            hasStrongEntityTag || instant.toEpochMilli() > 0
        } catch (_: Exception) {
            false
        }
    }
}

/** An immutable snapshot of a task side's cached file digests for one validated root. */
data class SyncDigestCacheState(
    val rootUri: String,
    val files: Map<String, SyncCachedDigest>
)

/** Mutable per-run cache; only completed scans produce snapshots for persistence. */
internal class SyncDigestCache(
    root: Path,
    initialState: SyncDigestCacheState?,
    private val requireStrongEntityTag: Boolean = false,
    excludedPaths: Set<String> = emptySet()
) {
    private val rootUri = root.toUri().toString()
    private val excludedPaths = excludedPaths.toSet()
    private val files = TreeMap<String, SyncCachedDigest>().apply {
        initialState?.takeIf { it.rootUri == rootUri }?.files
            ?.filter { (_, cached) -> cached.isValid() }
            ?.let { putAll(it) }
    }

    fun find(relativePath: String, attributes: BasicFileAttributes): String? {
        val modifiedTime = attributes.lastModifiedTime()
        val strongEntityTag = attributes.strongEntityTag?.rawValue
        // A stricter review pass may need to rehash this file even though its digest remains a
        // valid seed for a later ordinary scan. Keep it unless the file's own metadata proves it
        // stale; policy alone must not discard useful cache state.
        if (!isReusableForCurrentRun(relativePath, strongEntityTag)) return null
        if (modifiedTime.toMillis() <= 0 && strongEntityTag == null) {
            files.remove(relativePath)
            return null
        }
        val cached = files[relativePath]
        if (cached?.matches(
                attributes.size(), modifiedTime.toString(), attributes.fileKey()?.toString(), strongEntityTag
            ) == true
        ) {
            return cached.digest
        }
        files.remove(relativePath)
        return null
    }

    fun remember(relativePath: String, attributes: BasicFileAttributes, digest: String): Boolean {
        val cached = SyncCachedDigest.create(attributes, digest)
        if (cached == null) {
            files.remove(relativePath)
            return false
        }
        files[relativePath] = cached
        return true
    }

    fun finishScan(seenFiles: Set<String>): SyncDigestCacheState {
        files.keys.retainAll(seenFiles)
        return snapshot()
    }

    fun invalidate(relativePath: String, includeDescendants: Boolean): Boolean {
        val removed = files.remove(relativePath) != null
        if (!includeDescendants) return removed
        val prefix = "$relativePath/"
        var removedDescendant = false
        val iterator = files.tailMap(prefix, true).entries.iterator()
        while (iterator.hasNext()) {
            if (!iterator.next().key.startsWith(prefix)) break
            iterator.remove()
            removedDescendant = true
        }
        return removed || removedDescendant
    }

    fun snapshot(): SyncDigestCacheState = SyncDigestCacheState(rootUri, files.toMap())

    private fun isReusableForCurrentRun(relativePath: String, strongEntityTag: String?): Boolean =
        (!requireStrongEntityTag || strongEntityTag != null) &&
            excludedPaths.none { relativePath == it || relativePath.startsWith("$it/") }
}
