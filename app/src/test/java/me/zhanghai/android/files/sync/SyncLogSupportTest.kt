package me.zhanghai.android.files.sync

import at.bitfire.dav4jvm.exception.HttpException
import android.content.res.Configuration
import android.os.LocaleList
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncLogSupportTest {
    @Test fun runViewerOmitsRepeatedMetadataWhileCopiedHistoryKeepsIt() {
        val context = RuntimeEnvironment.getApplication().createConfigurationContext(Configuration().apply {
            setLocales(LocaleList(Locale.ENGLISH))
        })
        val entry = SyncLog(1, "FAILURE", "album/problem.mp3", SyncLogData.encode(
            "run" to "abc12345", "trigger" to "manual", "mode" to "TWO_WAY",
            "exceptionTypes" to listOf("IOException"), "httpStatus" to 403,
            "stage" to "applying", "reason" to "permission_denied"))
        val row = SyncLogFormatter.formatEvent(context, entry)
        val copy = SyncLogFormatter.formatAll(context, listOf(entry))
        assertFalse(row.contains("abc12345"))
        assertFalse(row.contains("Manual run"))
        assertTrue(row.contains("album/problem.mp3") && row.contains("HTTP 403"))
        assertTrue(copy.contains("abc12345") && copy.contains("Manual run"))
        assertTrue(copy.contains("album/problem.mp3") && copy.contains("HTTP 403"))
    }

    @Test fun unicodeCollisionReportsTheCollidingSideAndRelativeNameWithoutRawMessages() {
        val rawSecret = "https://user:secret@example.invalid/dav?token=secret"
        val failure = SyncFailureDiagnostic.from(
            java.io.IOException(rawSecret, AmbiguousSyncPathException("album/ほ\u3099くら.mp3", SyncSide.LEFT)),
            "scan_right", SyncSide.RIGHT, ""
        )

        assertEquals(SyncSide.LEFT, failure.side)
        assertEquals("album/ほ\u3099くら.mp3", failure.relativePath)
        assertEquals("ambiguous_unicode_name", failure.reason)
        assertFalse(failure.toJson().contains("secret"))
    }

    @Test fun unicodeCollisionReasonExplainsTheProblemInJapaneseAndEnglish() {
        val failure = SyncFailureDiagnostic.from(
            AmbiguousSyncPathException("album/ほ\u3099くら.mp3", SyncSide.LEFT),
            "scan_right", SyncSide.RIGHT, ""
        )
        for ((language, expected) in listOf("en" to "Multiple filenames", "ja" to "同じ名前になるファイル")) {
            val context = RuntimeEnvironment.getApplication().createConfigurationContext(
                Configuration().apply { setLocales(LocaleList(Locale.forLanguageTag(language))) }
            )
            val text = SyncLogFormatter.formatAll(context,
                listOf(SyncLog(1L, "FAILURE", failure.relativePath, failure.toJson())))

            assertTrue("language=$language, text=$text", text.contains(expected))
            assertTrue("The visual name ambiguity must be explained: $text",
                text.contains(if (language == "ja") "濁点" else "Unicode"))
            assertTrue("Give a concrete rename example: $text",
                text.contains(if (language == "ja") "_別版" else "_copy"))
            assertTrue(text.contains("album/ほ\u3099くら.mp3"))
        }
    }

    @Test fun operationLimitIsLazyAndKeepsGenerationTimes() {
        val buffer = SyncLogBuffer("run-id", 100L)
        val stored = mutableListOf<SyncLog>()
        var detailsBuilt = 0
        repeat(105) { index ->
            stored += buffer.addOperation("OPERATION", "file-$index", nowMillis = 200L + index) {
                detailsBuilt++
                SyncLogData.encode("kind" to "COPY")
            }
        }
        stored += buffer.finish("COMPLETE", details = SyncLogData.encode(
            "completed" to 105, "total" to 105, "bytes" to 10, "totalBytes" to 10,
            "elapsedMillis" to 500, "reason" to "completed"
        ), nowMillis = 999L)

        assertEquals(100, detailsBuilt)
        assertEquals(100, stored.count { it.event == "OPERATION" })
        assertEquals("200", stored.first { it.event == "OPERATION" }.timeMillis.toString())
        assertEquals(5, JSONObject(stored.single { it.event == "OPERATIONS_OMITTED" }.details).getInt("count"))
        assertEquals("COMPLETE", stored.last().event)
    }

    @Test fun utf8TruncationDoesNotSplitSupplementaryCodePoints() {
        val emoji = "A😀B"
        val truncated = SyncLogData.truncateUtf8(emoji, 5)
        assertEquals("A😀", truncated)
        assertEquals(5, truncated.toByteArray(Charsets.UTF_8).size)
        val bounded = SyncLogData.boundedJson(SyncLogData.encode(
            "failurePath" to "😀".repeat(1000),
            "exceptionTypes" to listOf("SyncPathFailure", "ForbiddenException", "HttpException", "IOException"),
            "httpStatus" to 403,
            "reason" to "permission_denied"
        ), 1536)
        val json = JSONObject(bounded)
        assertTrue(json.getJSONArray("exceptionTypes").length() > 0)
        assertEquals(403, json.getInt("httpStatus"))
        assertTrue(json.getString("failurePath").toByteArray(Charsets.UTF_8).size <= 512)
    }

    @Test fun discardingPendingLogsDoesNotResetPerRunOperationLimit() {
        val buffer = SyncLogBuffer("run-id", 100L)
        var detailsBuilt = 0
        repeat(SyncLogBuffer.MAX_OPERATION_DETAILS) {
            buffer.addOperation("OPERATION", "file-$it", nowMillis = 200L + it) {
                detailsBuilt++
                "{}"
            }
        }

        buffer.discard()
        val discardedRun = buffer.addOperation("OPERATION", "over-limit", nowMillis = 500L) {
            detailsBuilt++
            "{}"
        }
        val finalLogs = buffer.finish("PAUSED", nowMillis = 501L)

        assertTrue(discardedRun.isEmpty())
        assertEquals(SyncLogBuffer.MAX_OPERATION_DETAILS, detailsBuilt)
        assertEquals(1, JSONObject(finalLogs.single { it.event == "OPERATIONS_OMITTED" }.details).getInt("count"))
    }

    @Test fun diagnosticKeepsDavStatusAndPathWithoutRawExceptionMessage() {
        val rawSecret = "https://user:secret@example.invalid/dav?token=secret"
        val exception = SyncPathFailure(SyncSide.RIGHT, "deep/private.txt", HttpException(403, rawSecret))
        val diagnostic = SyncFailureDiagnostic.from(exception, "scan_right", SyncSide.LEFT, "",
            sourceSide = SyncSide.LEFT, targetSide = SyncSide.RIGHT)
        val json = JSONObject(diagnostic.toJson())

        assertEquals("scan_right", json.getString("stage"))
        assertEquals("RIGHT", json.getString("failureSide"))
        assertEquals("LEFT", json.getString("failureSourceSide"))
        assertEquals("RIGHT", json.getString("failureTargetSide"))
        assertEquals(403, json.getInt("httpStatus"))
        assertEquals("permission_denied", json.getString("reason"))
        assertEquals("deep/private.txt", json.getString("failurePath"))
        assertFalse(diagnostic.toJson().contains("secret@example"))
        assertFalse(diagnostic.toJson().contains("token=secret"))
        assertTrue(json.get("exceptionTypes") is JSONArray)
    }

    @Test fun formatterShowsOperationDirectionAndLocaleSpecificText() {
        val context = RuntimeEnvironment.getApplication()
        val englishContext = context.createConfigurationContext(Configuration(context.resources.configuration).apply {
            setLocales(LocaleList(Locale.ENGLISH))
        })
        val log = SyncLog(1L, "OPERATION", "photo.jpg", SyncLogData.encode(
            "run" to "a1b2c3d4", "trigger" to "manual", "mode" to "ONE_WAY", "kind" to "COPY",
            "source" to "LEFT", "target" to "RIGHT", "overwrite" to true, "size" to 7,
            "elapsedMillis" to 12
        ))
        val english = SyncLogFormatter.formatAll(englishContext, listOf(log))
        assertTrue(english.contains("Left folder → Right folder"))
        assertTrue(english.contains("overwritten"))
        assertTrue(english.contains("Run a1b2c3d4"))
        assertFalse(english.contains("0 of 0"))

        val failure = SyncFailureDiagnostic.from(
            SyncPathFailure(SyncSide.RIGHT, "folder/private.txt", HttpException(403, "secret")),
            "scan_right", SyncSide.RIGHT, ""
        )
        val failureText = SyncLogFormatter.formatAll(englishContext,
            listOf(SyncLog(2L, "FAILURE", failure.relativePath, failure.toJson())))
        assertTrue(failureText.contains("Failed path: folder/private.txt"))
        assertFalse(failureText.contains("secret"))
        assertTrue(failureText.contains("HTTP 403"))
        val ambiguousCopyFailure = SyncFailureDiagnostic.from(
            HttpException(403, "secret"), "applying", null, "source.txt", SyncSide.LEFT, SyncSide.RIGHT
        )
        val ambiguousCopyText = SyncLogFormatter.formatAll(englishContext,
            listOf(SyncLog(3L, "FAILURE", "source.txt", ambiguousCopyFailure.toJson())))
        assertTrue(ambiguousCopyText.contains("Direction: Left folder → Right folder"))
        assertTrue(ambiguousCopyText.contains("Failing side unknown"))
        val localFailure = SyncFailureDiagnostic.from(java.io.IOException("secret"),
            "scan_left", SyncSide.LEFT, "file.txt")
        val localText = SyncLogFormatter.formatAll(englishContext,
            listOf(SyncLog(4L, "FAILURE", "file.txt", localFailure.toJson())))
        assertFalse(localText.contains("HTTP"))
        assertFalse(localText.contains("secret"))
        val phaseText = SyncLogFormatter.formatAll(englishContext, listOf(SyncLog(5L,
            "PHASE", "", SyncLogData.encode("stage" to "validation", "state" to "complete"))))
        assertTrue(phaseText.contains("Finished"))

        val configuration = Configuration(context.resources.configuration).apply {
            setLocales(LocaleList(Locale.JAPANESE))
        }
        val japaneseContext = context.createConfigurationContext(configuration)
        val japanese = SyncLogFormatter.formatAll(japaneseContext, listOf(log))
        assertTrue(japanese.contains("左側 → 右側"))
        assertTrue(japanese.contains("上書き"))
    }
}
