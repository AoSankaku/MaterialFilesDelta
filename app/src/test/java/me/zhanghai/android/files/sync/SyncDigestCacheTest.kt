/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import me.zhanghai.android.files.provider.webdav.StrongEntityTag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncDigestCacheTest {
    @Test fun reusableMetadataRequiresAStableFileKeyWhenAvailable() {
        val withFileKey = SyncCachedDigest(12, "2026-10-11T00:00:00Z", "file-key", "a".repeat(64))
        assertTrue(withFileKey.matches(12, "2026-10-11T00:00:00Z", "file-key"))
        assertFalse(withFileKey.matches(11, "2026-10-11T00:00:00Z", "file-key"))
        assertFalse(withFileKey.matches(12, "2026-10-11T00:00:00.000000001Z", "file-key"))
        assertFalse(withFileKey.matches(12, "2026-10-11T00:00:00Z", "other-key"))
        assertFalse(withFileKey.matches(12, "2026-10-11T00:00:00Z", null))

        val withoutFileKey = withFileKey.copy(fileKey = null)
        assertTrue(withoutFileKey.matches(12, "2026-10-11T00:00:00Z", null))
        assertFalse(withoutFileKey.matches(12, "2026-10-11T00:00:00Z", "file-key"))
    }

    @Test fun strongEntityTagsRequireQuotedValidStrongSyntax() {
        assertEquals("\"v-Case_sensitive\"", StrongEntityTag.parse("\"v-Case_sensitive\"")?.rawValue)
        assertEquals(null, StrongEntityTag.parse("W/\"weak\""))
        assertEquals(null, StrongEntityTag.parse("unquoted"))
        assertEquals(null, StrongEntityTag.parse("\"embedded\"quote\""))
        assertEquals(null, StrongEntityTag.parse("\"line\nbreak\""))
        assertEquals(null, StrongEntityTag.parse("\"\u0085\""))
    }

    @Test fun strongTagCacheIgnoresClockButRequiresExactTagAndIdentity() {
        val cached = SyncCachedDigest(
            12, "1970-01-01T00:00:00Z", "file-key", "a".repeat(64), "\"v-Case\""
        )

        assertTrue(cached.isValid())
        assertTrue(cached.matches(12, "1970-01-01T00:00:00Z", "file-key", "\"v-Case\""))
        assertTrue(cached.matches(12, "2026-10-11T00:00:00Z", "file-key", "\"v-Case\""))
        assertFalse(cached.matches(13, "1970-01-01T00:00:00Z", "file-key", "\"v-Case\""))
        assertFalse(cached.matches(12, "1970-01-01T00:00:00Z", "other-key", "\"v-Case\""))
        assertFalse(cached.matches(12, "1970-01-01T00:00:00Z", "file-key", "\"v-case\""))
        assertFalse(cached.matches(12, "1970-01-01T00:00:00Z", "file-key", null))
        assertFalse(cached.copy(strongEntityTag = "W/\"weak\"").isValid())
        assertFalse(cached.copy(modifiedTime = "not-an-ISO-time").isValid())

        val legacy = cached.copy(modifiedTime = "2026-10-11T00:00:00Z", strongEntityTag = null)
        assertTrue(legacy.matches(12, "2026-10-11T00:00:00Z", "file-key", null))
        assertFalse(legacy.matches(12, "2026-10-11T00:00:00Z", "file-key", "\"v-Case\""))
    }
}
