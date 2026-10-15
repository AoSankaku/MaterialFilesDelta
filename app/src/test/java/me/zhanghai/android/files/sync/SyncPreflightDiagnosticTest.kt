/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import android.content.res.Configuration
import android.os.LocaleList
import java.util.Locale
import me.zhanghai.android.files.TestFileSystemProvider
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SyncPreflightDiagnosticTest {
    @Before fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test fun sameSizeSourceEditReportsContentChangeOnSourceWithoutWriting() {
        SyncDavTestServer().use { fixture ->
            fixture.left.resolve("song.mp3").writeText("before")
            val result = runAfterPlanning(fixture) {
                fixture.left.resolve("song.mp3").writeText("edited")
                fixture.refresh(fixture.leftPath.resolve("song.mp3"))
            }

            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("plan_changed", result.detail)
            assertEquals(SyncSide.LEFT, result.failure?.side)
            assertEquals("entry_content_changed", result.failure?.reason)
            assertFalse(fixture.right.resolve("song.mp3").exists())
            assertNoSyncWrites(fixture)
            assertLocalizedReason(result, "File contents changed", "ファイルの内容が変わりました")
        }
    }

    @Test fun newlyAppearedTargetReportsTargetExistenceWithoutOverwriting() {
        SyncDavTestServer().use { fixture ->
            fixture.left.resolve("song.mp3").writeText("source")
            val result = runAfterPlanning(fixture) {
                fixture.right.resolve("song.mp3").writeText("keep this")
            }

            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("plan_changed", result.detail)
            assertEquals(SyncSide.RIGHT, result.failure?.side)
            assertEquals("entry_appeared", result.failure?.reason)
            assertEquals("keep this", fixture.right.resolve("song.mp3").readText())
            assertNoSyncWrites(fixture)
            assertLocalizedReason(result, "An unexpected file or folder exists", "予定になかったファイルまたはフォルダーが存在します")
        }
    }

    @Test fun disappearedSourceReportsMissingOnSourceWithoutWriting() {
        SyncDavTestServer().use { fixture ->
            fixture.left.resolve("song.mp3").writeText("source")
            val result = runAfterPlanning(fixture) {
                fixture.delete(fixture.leftPath.resolve("song.mp3"))
            }

            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("plan_changed", result.detail)
            assertEquals(SyncSide.LEFT, result.failure?.side)
            assertEquals("entry_disappeared", result.failure?.reason)
            assertFalse(fixture.right.resolve("song.mp3").exists())
            assertNoSyncWrites(fixture)
            assertLocalizedReason(result, "The expected file or folder is missing", "予定していたファイルまたはフォルダーが見つかりません")
        }
    }

    private fun runAfterPlanning(fixture: SyncDavTestServer, change: () -> Unit): SyncRunResult {
        var changed = false
        val callbacks = object : SyncCallbacks {
            override fun checkCancelled() = Unit
            override fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long) {
                if (!changed && status == SyncStatus.SYNCING && completed == 0) {
                    change()
                    fixture.requests.clear()
                    changed = true
                }
            }
            override fun onOperation(operation: SyncOperation) = Unit
            override fun onCheckpoint(baseline: Map<String, SyncEntry>) = Unit
        }
        return SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY,
            emptyMap(), null, callbacks).also { assertTrue(changed) }
    }

    private fun assertNoSyncWrites(fixture: SyncDavTestServer) {
        assertFalse(fixture.requests.any { it.method in setOf("PUT", "MOVE", "DELETE", "MKCOL") })
    }

    private fun assertLocalizedReason(result: SyncRunResult, english: String, japanese: String) {
        val application = RuntimeEnvironment.getApplication()
        for ((locale, expected) in listOf(Locale.ENGLISH to english, Locale.JAPANESE to japanese)) {
            val configuration = Configuration(application.resources.configuration).apply {
                setLocales(LocaleList(locale))
            }
            val context = application.createConfigurationContext(configuration)
            val failure = result.failure!!
            val formatted = SyncLogFormatter.formatAll(context,
                listOf(SyncLog(1L, "FAILURE", failure.relativePath, failure.toJson())))
            assertTrue(formatted, formatted.contains(expected))
            assertFalse(formatted.contains("Failing side unknown"))
        }
    }
}
