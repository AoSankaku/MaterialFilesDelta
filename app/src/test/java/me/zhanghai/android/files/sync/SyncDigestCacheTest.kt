/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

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
}
