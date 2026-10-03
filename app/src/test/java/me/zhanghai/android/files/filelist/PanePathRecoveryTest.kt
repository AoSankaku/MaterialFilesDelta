/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class PanePathRecoveryTest {
    @Test
    fun onlyMissingFoldersRecoverWhilePermissionAndConnectionFailuresPreservePane() {
        assertTrue(isMissingPanePathFailure(java8.nio.file.NoSuchFileException("/gone")))
        assertTrue(isMissingPanePathFailure(IOException(java8.nio.file.NotDirectoryException("/file"))))
        assertFalse(isMissingPanePathFailure(java8.nio.file.AccessDeniedException("/private")))
        assertFalse(isMissingPanePathFailure(IOException("Network unavailable")))
        assertFalse(isMissingPanePathFailure(SecurityException("Permission revoked")))
    }

    @Test
    fun returnsNearestAccessibleParent() {
        val recovered = findAccessibleParent(
            start = "/storage/photos/missing",
            fallback = "/storage/emulated/0",
            parent = ::parent,
            isAccessibleDirectory = { it == "/storage/photos" }
        )

        assertEquals("/storage/photos", recovered)
    }

    @Test
    fun fallsBackWhenNoAncestorIsUsable() {
        val recovered = findAccessibleParent(
            start = "/gone/nested/folder",
            fallback = "/storage/emulated/0",
            parent = ::parent,
            isAccessibleDirectory = { false }
        )

        assertEquals("/storage/emulated/0", recovered)
    }

    @Test
    fun continuesPastAnAncestorThatThrowsWhileCheckingAccess() {
        val recovered = findAccessibleParent(
            start = "/storage/photos/missing",
            fallback = "/storage/emulated/0",
            parent = ::parent,
            isAccessibleDirectory = {
                if (it == "/storage/photos") throw IOException("permission denied")
                it == "/storage"
            }
        )

        assertEquals("/storage", recovered)
    }

    @Test
    fun stopsOnParentCycles() {
        val recovered = findAccessibleParent(
            start = "first",
            fallback = "fallback",
            parent = { if (it == "first") "second" else "first" },
            isAccessibleDirectory = { false }
        )

        assertEquals("fallback", recovered)
    }

    @Test(expected = CancellationException::class)
    fun propagatesCancellation() {
        findAccessibleParent(
            start = "/gone/folder",
            fallback = "/storage/emulated/0",
            parent = ::parent,
            isAccessibleDirectory = { false },
            isCancelled = { true }
        )
    }

    private fun parent(path: String): String? =
        path.substringBeforeLast('/', missingDelimiterValue = "").ifEmpty { null }
}
