package me.zhanghai.android.files.sync

import android.content.Context
import android.text.format.Formatter
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import at.bitfire.dav4jvm.exception.HttpException
import javax.net.ssl.SSLException

internal class SyncPathFailure(
    val side: SyncSide?,
    val relativePath: String,
    cause: Throwable
) : IOException("Sync operation failed", cause)

internal fun Throwable.unwrapSyncPathFailure(): Throwable {
    var error = this
    while (error is SyncPathFailure && error.cause != null) error = error.cause!!
    return error
}

data class SyncFailureDiagnostic(
    val stage: String,
    val side: SyncSide?,
    val relativePath: String,
    val exceptionTypes: List<String>,
    val httpStatus: Int?,
    val reason: String,
    val sourceSide: SyncSide? = null,
    val targetSide: SyncSide? = null
) {
    // Only dedicated reasons with a task-screen explanation replace the generic I/O error.
    internal val taskErrorDetail: String
        get() = if (reason == "ambiguous_unicode_name") reason else "io_error"

    fun toJson(): String = SyncLogData.encode(
        "stage" to stage,
        "failureSide" to side?.name,
        "failureSourceSide" to sourceSide?.name,
        "failureTargetSide" to targetSide?.name,
        "failurePath" to relativePath,
        "exceptionTypes" to exceptionTypes,
        "httpStatus" to httpStatus,
        "reason" to reason
    )

    companion object {
        fun from(
            error: Throwable,
            stage: String,
            side: SyncSide?,
            relativePath: String,
            sourceSide: SyncSide? = null,
            targetSide: SyncSide? = null
        ): SyncFailureDiagnostic {
            var actualSide = side
            var actualPath = relativePath
            var root = error
            while (root is SyncPathFailure) {
                if (root.side != null) actualSide = root.side
                if (actualPath.isBlank()) actualPath = root.relativePath
                root = root.cause ?: break
            }
            (root as? StaleSyncPlanException)?.side?.let { actualSide = it }
            val chain = generateSequence(error as Throwable?) { it.cause }.take(4).toList()
            chain.filterIsInstance<AmbiguousSyncPathException>().firstOrNull()?.let {
                it.side?.let { collisionSide -> actualSide = collisionSide }
                if (actualPath.isBlank()) actualPath = it.relativePath
            }
            val names = chain.map { it.javaClass.simpleName.take(64).ifBlank { "Exception" } }
            val status = chain.firstNotNullOfOrNull(::httpStatus)
            return SyncFailureDiagnostic(
                stage = stage.take(32),
                side = actualSide,
                relativePath = actualPath,
                exceptionTypes = names,
                httpStatus = status,
                reason = classify(chain, status),
                sourceSide = sourceSide,
                targetSide = targetSide
            )
        }

        private fun classify(chain: List<Throwable>, status: Int?): String {
            val names = chain.map { it.javaClass.simpleName }
            if (names.any { it == "SyncRecoveryException" }) return "recovery_required"
            if (chain.any { it is AmbiguousSyncPathException }) return "ambiguous_unicode_name"
            chain.filterIsInstance<StaleSyncPlanException>().firstOrNull()?.let {
                return it.change?.reason ?: "changed_during_sync"
            }
            if (status != null) {
                return when (status) {
                    401, 403 -> "permission_denied"
                    404 -> "not_found"
                    408, 504 -> "timeout"
                    429, 500, 502, 503 -> "remote_unavailable"
                    else -> "http_error"
                }
            }
            if (chain.any { it is UnknownHostException }) return "dns"
            if (chain.any { it is SocketTimeoutException }) return "timeout"
            if (chain.any { it is SSLException }) return "tls"
            if (chain.any { it is ConnectException || it is NoRouteToHostException || it is SocketException }) {
                return "connection"
            }
            if (names.any { it in setOf("AccessDeniedException", "UnauthorizedException", "ForbiddenException") }) {
                return "permission_denied"
            }
            if (names.any { it in setOf("NoSuchFileException", "NotFoundException") }) return "not_found"
            if (names.any { it == "SocketTimeoutException" }) return "timeout"

            // These messages are emitted only by this module. Never persist an arbitrary exception message.
            val safeMessage = chain.mapNotNull { it.message }.firstOrNull { it in SAFE_MESSAGES }
            return when (safeMessage) {
                "Unsupported sync root", "Unsupported sync entry" -> "unsupported_root"
                "Sync tree is too deep", "Sync tree is too large" -> "tree_limit"
                "Sync file changed during access", "Sync file changed during scan",
                "Sync tree changed during scan" -> "changed_during_sync"
                "Sync recovery required" -> "recovery_required"
                "Sync plan changed" -> "changed_during_sync"
                else -> "other"
            }
        }

        private fun httpStatus(error: Throwable): Int? {
            if (error is HttpException) return error.code.takeIf { it in 100..599 }
            when (error.javaClass.simpleName) {
                "UnauthorizedException" -> return 401
                "ForbiddenException" -> return 403
                "NotFoundException" -> return 404
                "ConflictException" -> return 409
                "PreconditionFailedException" -> return 412
                "ServiceUnavailableException" -> return 503
            }
            return null
        }

        private val SAFE_MESSAGES = setOf(
            "Unsupported sync root", "Unsupported sync entry", "Sync tree is too deep", "Sync tree is too large",
            "Sync file changed during access", "Sync file changed during scan", "Sync tree changed during scan",
            "Sync recovery required", "Sync plan changed"
        )
    }
}

internal object SyncLogData {
    fun encode(vararg values: Pair<String, Any?>): String = JSONObject().apply {
        for ((key, value) in values) if (value != null) put(key, value.toJsonValue())
    }.toString()

    private fun Any?.toJsonValue(): Any? = when (this) {
        is Iterable<*> -> JSONArray().also { array ->
            (this@toJsonValue as Iterable<*>).forEach { array.put(it.toJsonValue()) }
        }
        is Array<*> -> JSONArray().also { array ->
            (this@toJsonValue as Array<*>).forEach { array.put(it.toJsonValue()) }
        }
        else -> this
    }

    fun parse(value: String): JSONObject? = if (value.isBlank()) null else try {
        JSONObject(value)
    } catch (_: JSONException) {
        null
    }

    fun boundedJson(value: String, maxBytes: Int): String {
        if (value.toByteArray(Charsets.UTF_8).size <= maxBytes) return value
        val input = parse(value) ?: return JSONObject().put("truncated", true).toString()
        val keys = input.keys().asSequence().toList()
        val output = JSONObject()
        for (key in keys) {
            val item = input.opt(key)
            when (item) {
                is String -> output.put(key, truncateUtf8(item, if (key == "failurePath") 512 else 160))
                is JSONArray -> {
                    val array = JSONArray()
                    if (key == "exceptionTypes") {
                        for (index in 0 until minOf(item.length(), 4)) {
                            array.put(truncateUtf8(item.optString(index), 64))
                        }
                    }
                    output.put(key, array)
                }
                is JSONObject -> output.put(key, JSONObject())
                else -> output.put(key, item)
            }
            if (output.toString().toByteArray(Charsets.UTF_8).size > maxBytes) output.remove(key)
        }
        if (output.length() == 0) output.put("truncated", true)
        return output.toString()
    }

    fun truncateUtf8(value: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        if (value.toByteArray(Charsets.UTF_8).size <= maxBytes) return value
        val result = StringBuilder()
        var bytes = 0
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            val count = when {
                codePoint <= 0x7F -> 1
                codePoint <= 0x7FF -> 2
                codePoint <= 0xFFFF -> 3
                else -> 4
            }
            if (bytes + count > maxBytes) break
            result.appendCodePoint(codePoint)
            bytes += count
            index += Character.charCount(codePoint)
        }
        return result.toString()
    }
}

/** Batches ordinary events and limits detailed operation history for one run. Caller holds the manager lock. */
internal class SyncLogBuffer(private val runId: String, nowMillis: Long) {
    private val pending = ArrayList<SyncLog>()
    private var operations = 0
    private var omittedOperations = 0
    private var lastFlushMillis = nowMillis

    fun addOperation(
        event: String,
        path: String,
        nowMillis: Long = System.currentTimeMillis(),
        details: () -> String
    ): List<SyncLog> {
        if (operations >= MAX_OPERATION_DETAILS) {
            omittedOperations++
            return flushIfDue(nowMillis, false)
        }
        operations++
        pending += SyncLog(nowMillis, event, path, details())
        return flushIfDue(nowMillis, false)
    }

    fun add(
        event: String,
        path: String = "",
        details: String = "",
        nowMillis: Long = System.currentTimeMillis(),
        operation: Boolean = false,
        flush: Boolean = false
    ): List<SyncLog> {
        if (operation) {
            if (operations >= MAX_OPERATION_DETAILS) {
                omittedOperations++
                return flushIfDue(nowMillis, flush)
            }
            operations++
        }
        pending += SyncLog(nowMillis, event, path, details)
        return flushIfDue(nowMillis, flush)
    }

    fun finish(
        event: String,
        path: String = "",
        details: String = "",
        nowMillis: Long = System.currentTimeMillis()
    ): List<SyncLog> {
        if (omittedOperations > 0) {
            pending += SyncLog(nowMillis, "OPERATIONS_OMITTED", relativePath = "", details = SyncLogData.encode(
                "run" to runId, "count" to omittedOperations
            ))
        }
        pending += SyncLog(nowMillis, event, path, details)
        return drain(nowMillis)
    }

    fun drainPending(nowMillis: Long = System.currentTimeMillis()): List<SyncLog> = drain(nowMillis)

    fun discard() {
        pending.clear()
        omittedOperations = 0
        lastFlushMillis = System.currentTimeMillis()
    }

    private fun flushIfDue(nowMillis: Long, force: Boolean): List<SyncLog> =
        if (force || pending.size >= BATCH_SIZE || nowMillis - lastFlushMillis >= FLUSH_INTERVAL_MILLIS) {
            drain(nowMillis)
        } else emptyList()

    private fun drain(nowMillis: Long): List<SyncLog> {
        if (pending.isEmpty()) return emptyList()
        return pending.toList().also {
            pending.clear()
            lastFlushMillis = nowMillis
        }
    }

    companion object {
        const val MAX_OPERATION_DETAILS = 100
        const val BATCH_SIZE = 20
        const val FLUSH_INTERVAL_MILLIS = 2000L
    }
}

internal object SyncLogFormatter {
    fun format(context: Context, log: SyncLog): String = format(context, log,
        java.text.DateFormat.getDateTimeInstance(), includeRunMetadata = true)

    /** Formats one row for the run view without repeating the run header metadata. */
    fun formatEvent(context: Context, log: SyncLog, includeRunMetadata: Boolean = false): String =
        format(context, log, java.text.DateFormat.getDateTimeInstance(), includeRunMetadata)

    /** Formats a result without the timestamp so a run summary can display it only once. */
    fun formatEventContent(context: Context, log: SyncLog, includeRunMetadata: Boolean = false): String =
        context.getString(eventMessage(log.event)) + formatBody(context, log, includeRunMetadata)

    private fun format(
        context: Context,
        log: SyncLog,
        dateFormatter: java.text.DateFormat,
        includeRunMetadata: Boolean
    ): String {
        val title = context.getString(eventMessage(log.event))
        return context.getString(me.zhanghai.android.files.R.string.sync_log_entry,
            dateFormatter.format(java.util.Date(log.timeMillis)), title) + formatBody(context, log, includeRunMetadata)
    }

    private fun formatBody(context: Context, log: SyncLog, includeRunMetadata: Boolean): String {
        val body = SyncLogData.parse(log.details)?.let { details(context, it, includeRunMetadata) }.orEmpty()
        val detailJson = SyncLogData.parse(log.details)
        val logPath = detailJson?.optString("failurePath").orEmpty()
            .takeIf(String::isNotBlank) ?: log.relativePath
        val path = logPath.takeIf(String::isNotBlank)?.let {
            if (detailJson?.has("exceptionTypes") == true) "\n" + context.getString(
                me.zhanghai.android.files.R.string.sync_log_failure_path, it) else "\n$it"
        }.orEmpty()
        val legacySide = when {
            log.event.endsWith("_LEFT") -> side(context, "LEFT")
            log.event.endsWith("_RIGHT") -> side(context, "RIGHT")
            else -> ""
        }
        val visibleBody = listOf(body, legacySide).filter(String::isNotBlank).joinToString(" · ")
        return if (visibleBody.isBlank()) path else "\n$visibleBody$path"
    }

    fun formatAll(context: Context, logs: List<SyncLog>): String {
        val dateFormatter = java.text.DateFormat.getDateTimeInstance()
        return logs.asReversed().joinToString("\n\n") {
            format(context, it, dateFormatter, includeRunMetadata = true)
        }
    }

    private fun details(context: Context, json: JSONObject, includeRunMetadata: Boolean): String {
        val values = mutableListOf<String>()
        if (includeRunMetadata) {
            (json.opt("run") as? String)?.takeIf(String::isNotBlank)?.let {
                values += context.getString(me.zhanghai.android.files.R.string.sync_log_run_id, it)
            }
            (json.opt("trigger") as? String)?.takeIf(String::isNotBlank)?.let { trigger ->
                values += context.getString(if (trigger == "manual") me.zhanghai.android.files.R.string.sync_log_manual
                    else me.zhanghai.android.files.R.string.sync_log_scheduled)
            }
            (json.opt("mode") as? String)?.takeIf(String::isNotBlank)?.let { mode ->
                values += context.getString(if (mode == SyncMode.TWO_WAY.name) me.zhanghai.android.files.R.string.sync_mode_two_way
                    else me.zhanghai.android.files.R.string.sync_mode_one_way)
            }
        }
        json.optString("stage").takeIf(String::isNotBlank)?.let { values += context.getString(stageMessage(it)) }
        when (json.optString("state")) {
            "started" -> values += context.getString(me.zhanghai.android.files.R.string.sync_log_phase_started)
            "complete" -> values += context.getString(me.zhanghai.android.files.R.string.sync_log_phase_complete)
        }
        json.optString("side").takeIf(String::isNotBlank)?.let { values += side(context, it) }

        if (json.has("folders") || json.has("files")) {
            values += context.getString(me.zhanghai.android.files.R.string.sync_log_snapshot,
                json.optInt("folders"), json.optInt("files"),
                Formatter.formatFileSize(context, json.optLong("bytes")))
        }
        if (json.has("copy") || json.has("directories") || json.has("delete") || json.has("conflicts")) {
            values += context.getString(me.zhanghai.android.files.R.string.sync_log_plan,
                json.optInt("copy"), json.optInt("directories"), json.optInt("delete"), json.optInt("conflicts"))
        }
        if (json.has("kind")) {
            val kindValue = json.optString("kind")
            val kind = when (kindValue) {
                "COPY" -> context.getString(me.zhanghai.android.files.R.string.sync_log_copy)
                "CREATE_DIRECTORY" -> context.getString(me.zhanghai.android.files.R.string.sync_log_create_directory)
                "DELETE" -> context.getString(me.zhanghai.android.files.R.string.sync_log_delete)
                else -> kindValue
            }
            when (kindValue) {
                "COPY" -> {
                    val mode = if (json.optBoolean("overwrite")) context.getString(me.zhanghai.android.files.R.string.sync_log_overwrite)
                        else context.getString(me.zhanghai.android.files.R.string.sync_log_new_item)
                    values += context.getString(me.zhanghai.android.files.R.string.sync_log_copy_operation,
                        side(context, json.optString("source")), side(context, json.optString("target")),
                        mode, Formatter.formatFileSize(context, json.optLong("size")), json.optLong("elapsedMillis"))
                }
                "CREATE_DIRECTORY" -> values += context.getString(me.zhanghai.android.files.R.string.sync_log_create_operation,
                    side(context, json.optString("target")), json.optLong("elapsedMillis"))
                "DELETE" -> values += context.getString(me.zhanghai.android.files.R.string.sync_log_delete_operation,
                    side(context, json.optString("target")), json.optLong("elapsedMillis"))
                else -> values += kind
            }
        }
        if (json.has("completed") && json.has("total")) {
            values += context.getString(me.zhanghai.android.files.R.string.sync_log_final,
                json.optInt("completed"), json.optInt("total"),
                Formatter.formatFileSize(context, json.optLong("bytes")),
                Formatter.formatFileSize(context, json.optLong("totalBytes")), json.optLong("elapsedMillis"),
                reason(context, json.optString("reason")))
        }
        if (json.has("reason") && !json.has("completed") && !json.has("exceptionTypes")) {
            values += reason(context, json.optString("reason"))
        }
        val exceptionTypes = json.optJSONArray("exceptionTypes")
        if (exceptionTypes != null) {
            val classes = (0 until minOf(exceptionTypes.length(), 4)).joinToString(" → ") { exceptionTypes.optString(it) }
            val status = json.optInt("httpStatus").takeIf { it > 0 }
            val failureStage = context.getString(stageMessage(json.optString("stage")))
            val failureSide = json.optString("failureSide").takeIf(String::isNotBlank)
                ?.let { side(context, it) }
                ?: context.getString(me.zhanghai.android.files.R.string.sync_log_failure_side_unknown)
            val sourceSide = json.optString("failureSourceSide")
            val targetSide = json.optString("failureTargetSide")
            if (sourceSide.isNotBlank() && targetSide.isNotBlank()) {
                values += context.getString(me.zhanghai.android.files.R.string.sync_log_failure_direction,
                    side(context, sourceSide), side(context, targetSide))
            }
            val failureReason = reason(context, json.optString("reason"))
            values += if (status != null) context.getString(me.zhanghai.android.files.R.string.sync_log_failure,
                failureStage, failureSide, classes, status.toString(), failureReason)
            else context.getString(me.zhanghai.android.files.R.string.sync_log_failure_local,
                failureStage, failureSide, classes, failureReason)
        }
        if (json.has("count")) values += context.getString(me.zhanghai.android.files.R.string.sync_log_omitted,
            json.optInt("count"))
        return values.joinToString(" · ")
    }

    private fun eventMessage(event: String): Int = when (event) {
        "STARTED", "RUN_STARTED" -> me.zhanghai.android.files.R.string.sync_log_run_started
        "COMPLETE" -> me.zhanghai.android.files.R.string.sync_log_run_complete
        "PAUSED", "INTERRUPTED" -> me.zhanghai.android.files.R.string.sync_log_run_paused
        "CONFLICT" -> me.zhanghai.android.files.R.string.sync_log_run_conflict
        "DELETION_REVIEW" -> me.zhanghai.android.files.R.string.sync_log_deletion_review
        "ERROR" -> me.zhanghai.android.files.R.string.sync_log_run_error
        "RECOVERY_REQUIRED" -> me.zhanghai.android.files.R.string.sync_log_recovery_required
        "MOBILE_DATA_BLOCKED" -> me.zhanghai.android.files.R.string.sync_log_mobile_data_blocked
        "PHASE" -> me.zhanghai.android.files.R.string.sync_log_phase
        "SNAPSHOT" -> me.zhanghai.android.files.R.string.sync_log_snapshot_title
        "PLAN" -> me.zhanghai.android.files.R.string.sync_log_plan_title
        "OPERATION" -> me.zhanghai.android.files.R.string.sync_log_operation_title
        "FAILURE" -> me.zhanghai.android.files.R.string.sync_log_failure_title
        "OPERATIONS_OMITTED" -> me.zhanghai.android.files.R.string.sync_log_omitted_title
        else -> when {
            event.startsWith("COPY_") -> me.zhanghai.android.files.R.string.sync_log_copy
            event.startsWith("CREATE_DIRECTORY_") -> me.zhanghai.android.files.R.string.sync_log_create_directory
            event.startsWith("DELETE_") -> me.zhanghai.android.files.R.string.sync_log_delete
            else -> me.zhanghai.android.files.R.string.sync_log_unknown
        }
    }

    private fun stageMessage(stage: String): Int = when (stage) {
        "validation" -> me.zhanghai.android.files.R.string.sync_log_stage_validation
        "scan_left" -> me.zhanghai.android.files.R.string.sync_log_stage_scan_left
        "scan_right" -> me.zhanghai.android.files.R.string.sync_log_stage_scan_right
        "planning" -> me.zhanghai.android.files.R.string.sync_log_stage_planning
        "applying" -> me.zhanghai.android.files.R.string.sync_log_stage_applying
        "recheck_left" -> me.zhanghai.android.files.R.string.sync_log_stage_recheck_left
        "recheck_right" -> me.zhanghai.android.files.R.string.sync_log_stage_recheck_right
        "recheck" -> me.zhanghai.android.files.R.string.sync_log_stage_recheck
        else -> me.zhanghai.android.files.R.string.sync_log_stage_unknown
    }

    private fun side(context: Context, value: String): String = when (value) {
        "LEFT" -> context.getString(me.zhanghai.android.files.R.string.sync_side_left)
        "RIGHT" -> context.getString(me.zhanghai.android.files.R.string.sync_side_right)
        else -> value
    }

    private fun reason(context: Context, value: String): String = context.getString(when (value) {
        "permission_denied" -> me.zhanghai.android.files.R.string.sync_log_reason_permission
        "not_found" -> me.zhanghai.android.files.R.string.sync_log_reason_not_found
        "connection" -> me.zhanghai.android.files.R.string.sync_log_reason_connection
        "dns" -> me.zhanghai.android.files.R.string.sync_log_reason_dns
        "timeout" -> me.zhanghai.android.files.R.string.sync_log_reason_timeout
        "tls" -> me.zhanghai.android.files.R.string.sync_log_reason_tls
        "unsupported_root" -> me.zhanghai.android.files.R.string.sync_log_reason_unsupported_root
        "ambiguous_unicode_name" -> me.zhanghai.android.files.R.string.sync_log_reason_ambiguous_unicode_name
        "tree_limit" -> me.zhanghai.android.files.R.string.sync_log_reason_tree_limit
        "changed_during_sync" -> me.zhanghai.android.files.R.string.sync_log_reason_changed
        "entry_appeared" -> me.zhanghai.android.files.R.string.sync_log_reason_entry_appeared
        "entry_disappeared" -> me.zhanghai.android.files.R.string.sync_log_reason_entry_disappeared
        "entry_type_changed" -> me.zhanghai.android.files.R.string.sync_log_reason_entry_type
        "entry_size_changed" -> me.zhanghai.android.files.R.string.sync_log_reason_entry_size
        "entry_content_changed" -> me.zhanghai.android.files.R.string.sync_log_reason_entry_content
        "recovery_required" -> me.zhanghai.android.files.R.string.sync_log_reason_recovery
        "remote_unavailable" -> me.zhanghai.android.files.R.string.sync_log_reason_remote_unavailable
        "http_error" -> me.zhanghai.android.files.R.string.sync_log_reason_http
        "completed" -> me.zhanghai.android.files.R.string.sync_log_reason_completed
        "conflict" -> me.zhanghai.android.files.R.string.sync_log_reason_conflict
        "deletion_review" -> me.zhanghai.android.files.R.string.sync_log_reason_deletion_review
        "plan_changed" -> me.zhanghai.android.files.R.string.sync_log_reason_plan_changed
        "callback_error" -> me.zhanghai.android.files.R.string.sync_log_reason_callback_error
        "mobile_data" -> me.zhanghai.android.files.R.string.sync_log_reason_mobile_data
        "user_pause" -> me.zhanghai.android.files.R.string.sync_log_reason_user_pause
        "notification_pause" -> me.zhanghai.android.files.R.string.sync_log_reason_notification_pause
        "scheduled_cancelled" -> me.zhanghai.android.files.R.string.sync_log_reason_scheduled_cancelled
        "service_stopped" -> me.zhanghai.android.files.R.string.sync_log_reason_service_stopped
        "task_disabled" -> me.zhanghai.android.files.R.string.sync_log_reason_task_disabled
        "task_deleted" -> me.zhanghai.android.files.R.string.sync_log_reason_task_deleted
        "interrupted", "cancelled" -> me.zhanghai.android.files.R.string.sync_log_reason_interrupted
        "error", "io_error" -> me.zhanghai.android.files.R.string.sync_log_reason_error
        "other" -> me.zhanghai.android.files.R.string.sync_log_reason_other
        else -> me.zhanghai.android.files.R.string.sync_log_reason_unknown
    })
}
