/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filejob

import android.app.Application
import java8.nio.file.LinkOption
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.cryptomator.isRawVaultCiphertextPath
import me.zhanghai.android.files.provider.common.readAttributes
import me.zhanghai.android.files.sync.SyncDavTestServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class WebDavRawVaultScanTest {
    @Before fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test fun siblingsShareAncestorProbesDuringOneScan() {
        SyncDavTestServer(nextcloudLayout = true).use { server ->
            assertTrue(server.right.resolve("destination/subfolder").mkdirs())
            val directory = server.rightPath.resolve("destination/subfolder")
            val targets = (1..12).map { directory.resolve("file$it.txt") }
            server.requests.clear()
            for (target in targets) assertFalse(target.isRawVaultCiphertextPath)
            val baseline = server.requests.count { it.method == "PROPFIND" }

            server.requests.clear()
            val scan = RawVaultMutationScan()
            for (target in targets) assertFalse(scan.isRawCiphertext(target))

            val probes = server.requests.filter { it.method == "PROPFIND" }
            val markerPath = "$directory/vault.cryptomator"
            assertEquals(1, probes.count { it.path == markerPath })
            assertEquals(null, scan.findCurrentVaultRoot())
            val optimized = server.requests.count { it.method == "PROPFIND" }
            assertTrue("PROPFIND before=$baseline after=$optimized", optimized * 4 < baseline)
            println("WEB_DAV_VAULT_SCAN PROPFIND before=$baseline after=$optimized")
        }
    }

    @Test fun inconclusiveAncestorProbeIsRetriedWithinTheScan() {
        SyncDavTestServer(nextcloudLayout = true).use { server ->
            val directory = server.rightPath
            val markerPath = "$directory/vault.cryptomator"
            server.forbiddenPaths += markerPath
            val scan = RawVaultMutationScan()
            assertFalse(scan.isRawCiphertext(directory.resolve("first.txt")))

            server.forbiddenPaths -= markerPath
            server.right.resolve("vault.cryptomator").writeText("vault marker")

            assertTrue(scan.isRawCiphertext(directory.resolve("second.txt")))
            assertEquals(2, server.requests.count { it.path == markerPath })
        }
    }

    @Test fun visitedFileMetadataIsReusedAndFinalWarningChecksFreshVaultMarkers() {
        SyncDavTestServer(nextcloudLayout = true).use { server ->
            server.right.resolve("file.txt").writeText("data")
            val file = server.rightPath.resolve("file.txt")
            val attributes = file.readAttributes(BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            server.requests.clear()
            val scan = RawVaultMutationScan()
            assertFalse(scan.isRawCiphertext(file, attributes))
            assertTrue(server.requests.none { it.path == file.toString() })

            server.right.resolve("masterkey.cryptomator").writeText("vault marker")
            assertFalse(scan.isRawCiphertext(server.rightPath.resolve("another.txt")))
            val freshRoot = checkNotNull(scan.findCurrentVaultRoot())
            assertEquals(server.rightPath, freshRoot)
            var warningShown = false
            val allowed = runWithRawVaultMutationWarning(listOf(freshRoot), {
                warningShown = true
                false
            }) { error("Canceled warning cannot start a mutation") }

            assertTrue(warningShown)
            assertFalse(allowed)
        }
    }
}
