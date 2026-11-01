/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.common

import java.lang.ref.WeakReference
import java8.nio.file.FileSystem
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import org.mockito.Mockito.mock

class FileSystemCacheTest {
    @Test
    fun lookupsReleaseKeysForCollectedFilesystemsAndKeepLiveEntries() {
        for (lookup in listOf("create", "getOrCreate", "get")) {
            val cache = FileSystemCache<Any, FileSystem>()
            val obsoleteKey = Any()
            val liveKey = Any()
            val obsoleteFileSystem = mock(FileSystem::class.java)
            val liveFileSystem = mock(FileSystem::class.java)
            cache.create(obsoleteKey) { obsoleteFileSystem }
            cache.create(liveKey) { liveFileSystem }

            // Simulate collection without depending on GC timing or retaining the dead value.
            @Suppress("UNCHECKED_CAST")
            val entries = FileSystemCache::class.java.getDeclaredField("fileSystems")
                .apply { isAccessible = true }.get(cache)
                as Map<Any, WeakReference<FileSystem>>
            assertSame(obsoleteFileSystem, entries.getValue(obsoleteKey).get())
            entries.getValue(obsoleteKey).clear()
            when (lookup) {
                "create" -> cache.create(Any()) { mock(FileSystem::class.java) }
                "getOrCreate" -> assertSame(liveFileSystem, cache.getOrCreate(liveKey) {
                    error("Live filesystem must be reused")
                })
                "get" -> assertSame(liveFileSystem, cache[liveKey])
            }
            assertFalse(lookup, obsoleteKey in entries)
            assertSame(liveFileSystem, cache[liveKey])
        }
    }
}
