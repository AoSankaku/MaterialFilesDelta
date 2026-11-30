/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import java.math.BigInteger
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.regex.Matcher
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException
import me.zhanghai.android.files.util.asFileNameOrNull

enum class BatchRenameMode { REPLACE, TEMPLATE }

data class BatchRenameOptions(
    val mode: BatchRenameMode = BatchRenameMode.REPLACE,
    val search: String = "",
    val replacement: String = "",
    val useRegex: Boolean = false,
    val matchCase: Boolean = true,
    val matchAll: Boolean = true,
    val keepExtension: Boolean = true,
    val counterStart: String = "1",
    val counterIncrement: String = "1",
    val counterPadding: String = "3"
)

data class BatchRenameItem(val name: String, val isDirectory: Boolean = false, val dateMillis: Long? = null)

enum class BatchRenameError {
    INVALID_REGEX, INVALID_REPLACEMENT, INVALID_COUNTER, INVALID_COUNTER_START,
    INVALID_COUNTER_INCREMENT, INVALID_COUNTER_PADDING, INVALID_NAME, DUPLICATE_NAME, NAME_EXISTS,
    MISSING_FILE_DATE
}

class BatchRenameException(val error: BatchRenameError, val detail: String? = null) :
    IllegalArgumentException(detail)

data class BatchRenamePreview(val name: String, val error: BatchRenameError? = null)

/** Pure preview: item order is the numbering order, and unmatched items do not consume a number. */
fun previewBatchRename(
    items: List<BatchRenameItem>,
    options: BatchRenameOptions,
    existingNames: Set<String> = emptySet()
): List<BatchRenamePreview> {
    val pattern = if (options.mode == BatchRenameMode.REPLACE && options.search.isNotEmpty()) {
        try {
            Pattern.compile(if (options.useRegex) options.search else Pattern.quote(options.search),
                if (options.matchCase) 0 else Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE)
        } catch (exception: PatternSyntaxException) {
            throw BatchRenameException(BatchRenameError.INVALID_REGEX, exception.description)
        }
    } else null
    val groupCount = pattern?.matcher("")?.groupCount() ?: 0
    val tokens = parseRenameTemplate(options.replacement,
        options.mode == BatchRenameMode.REPLACE && options.useRegex, groupCount, options)
    val usesDate = tokens.any { it is RenameToken.DateField }
    var counterIndex = 0
    val results = items.map { item ->
        val baseName = if (options.keepExtension && !item.isDirectory) {
            item.name.asFileNameOrNull()?.baseName?.takeIf { it.isNotEmpty() } ?: item.name
        } else item.name
        val suffix = item.name.substring(baseName.length)
        val matcher = pattern?.matcher(baseName)
        val matches = matcher?.find() == true
        if (usesDate && item.dateMillis == null && (options.mode == BatchRenameMode.TEMPLATE || matches)) {
            ++counterIndex
            return@map BatchRenamePreview(item.name, BatchRenameError.MISSING_FILE_DATE)
        }
        val newBaseName = when {
            options.mode == BatchRenameMode.TEMPLATE ->
                renderRenameTemplate(tokens, item, counterIndex, null, baseName)
            !matches -> baseName
            else -> {
                val result = StringBuilder()
                var end = 0
                do {
                    result.append(baseName, end, matcher!!.start())
                    result.append(renderRenameTemplate(tokens, item, counterIndex, matcher, baseName))
                    end = matcher.end()
                } while (options.matchAll && matcher.find())
                result.append(baseName, end, baseName.length).toString()
            }
        }
        if (options.mode == BatchRenameMode.TEMPLATE || matches) ++counterIndex
        val newName = newBaseName + suffix
        BatchRenamePreview(newName, if (newName.asFileNameOrNull() == null || newName == "." || newName == "..") {
            BatchRenameError.INVALID_NAME
        } else null)
    }
    val counts = results.groupingBy { it.name }.eachCount()
    val unselectedNames = existingNames - items.mapTo(mutableSetOf()) { it.name }
    return results.map { result ->
        result.copy(error = result.error ?: when {
            counts.getValue(result.name) > 1 -> BatchRenameError.DUPLICATE_NAME
            result.name in unselectedNames -> BatchRenameError.NAME_EXISTS
            else -> null
        })
    }
}

private sealed interface RenameToken {
    data class Literal(val value: String) : RenameToken
    data class Group(val index: Int) : RenameToken
    data class DateField(val pattern: String) : RenameToken
    data class Counter(val start: BigInteger, val increment: BigInteger, val padding: Int) : RenameToken
    data object OriginalName : RenameToken
}

private fun parseRenameTemplate(
    value: String, useGroups: Boolean, groupCount: Int, options: BatchRenameOptions
): List<RenameToken> {
    val tokens = mutableListOf<RenameToken>()
    val literal = StringBuilder()
    fun flushLiteral() {
        if (literal.isNotEmpty()) {
            tokens += RenameToken.Literal(literal.toString())
            literal.setLength(0)
        }
    }
    var index = 0
    while (index < value.length) {
        val character = value[index]
        if (character == '\\' && useGroups) {
            if (++index == value.length) throw BatchRenameException(BatchRenameError.INVALID_REPLACEMENT)
            literal.append(value[index++])
            continue
        }
        if (character == '[') {
            if (value.startsWith("[[", index)) {
                literal.append('[')
                index += 2
                continue
            }
            val end = value.indexOf(']', index + 1)
            if (end != -1) {
                val token = value.substring(index + 1, end)
                val renameToken = when (token) {
                    "n" -> RenameToken.Counter(
                        parseSimpleCounterValue(options.counterStart,
                            BatchRenameError.INVALID_COUNTER_START),
                        parseSimpleCounterValue(options.counterIncrement,
                            BatchRenameError.INVALID_COUNTER_INCREMENT).takeIf { it != BigInteger.ZERO }
                            ?: throw BatchRenameException(BatchRenameError.INVALID_COUNTER_INCREMENT),
                        parseSimpleCounterPadding(options.counterPadding)
                    )
                    "name" -> RenameToken.OriginalName
                    "date" -> RenameToken.DateField("yyyy-MM-dd")
                    "time" -> RenameToken.DateField("HH-mm-ss")
                    else -> null
                }
                if (renameToken != null) {
                    flushLiteral()
                    tokens += renameToken
                    index = end + 1
                    continue
                }
            }
            literal.append(character)
            ++index
            continue
        }
        if (character == ']' && value.startsWith("]]", index)) {
            literal.append(']')
            index += 2
            continue
        }
        if (character != '$' || index + 1 == value.length) {
            literal.append(character)
            ++index
            continue
        }
        if (value[index + 1] == '$') {
            literal.append('$')
            index += 2
            continue
        }
        if (value[index + 1] == '{') {
            val end = value.indexOf('}', index + 2)
            if (end == -1) throw BatchRenameException(BatchRenameError.INVALID_COUNTER)
            flushLiteral()
            tokens += parseRenameCounter(value.substring(index + 2, end))
            index = end + 1
            continue
        }
        if (useGroups && value[index + 1] in '0'..'9') {
            var end = index + 2
            var group = value[index + 1].digitToInt()
            if (group > groupCount) throw BatchRenameException(BatchRenameError.INVALID_REPLACEMENT)
            // Like Java replacement strings, consume more digits only while the group exists.
            while (end < value.length && value[end] in '0'..'9') {
                val next = group * 10 + value[end].digitToInt()
                if (next > groupCount) break
                group = next
                ++end
            }
            flushLiteral()
            tokens += RenameToken.Group(group)
            index = end
            continue
        }
        val dateVariable = RENAME_DATE_VARIABLES.entries.firstOrNull { value.startsWith(it.key, index) }
        if (dateVariable != null) {
            flushLiteral()
            tokens += RenameToken.DateField(dateVariable.value)
            index += dateVariable.key.length
            continue
        }
        literal.append(character)
        ++index
    }
    flushLiteral()
    return tokens
}

private fun parseRenameCounter(parameters: String): RenameToken.Counter {
    var start = BigInteger.ZERO
    var increment = BigInteger.ONE
    var padding = 0
    val seen = mutableSetOf<String>()
    if (parameters.isNotEmpty()) {
        for (parameter in parameters.split(';')) {
            val parts = parameter.split('=', limit = 2)
            val key = parts[0].trim()
            if (parts.size != 2 || !seen.add(key) || !parts[1].trim().matches(Regex("[+-]?\\d{1,20}"))) {
                throw BatchRenameException(BatchRenameError.INVALID_COUNTER)
            }
            val number = parts[1].trim().toBigInteger()
            when (key) {
                "start" -> start = number
                "increment" -> {
                    if (number == BigInteger.ZERO) throw BatchRenameException(BatchRenameError.INVALID_COUNTER)
                    increment = number
                }
                "padding" -> {
                    if (number < BigInteger.ZERO || number > BigInteger.valueOf(20)) {
                        throw BatchRenameException(BatchRenameError.INVALID_COUNTER)
                    }
                    padding = number.toInt()
                }
                else -> throw BatchRenameException(BatchRenameError.INVALID_COUNTER)
            }
        }
    }
    return RenameToken.Counter(start, increment, padding)
}

private fun parseSimpleCounterValue(value: String, error: BatchRenameError): BigInteger {
    if (!value.matches(Regex("[+-]?\\d{1,20}"))) throw BatchRenameException(error)
    return value.toBigInteger()
}

private fun parseSimpleCounterPadding(value: String): Int {
    val padding = parseSimpleCounterValue(value, BatchRenameError.INVALID_COUNTER_PADDING)
    if (padding < BigInteger.ZERO || padding > BigInteger.valueOf(20)) {
        throw BatchRenameException(BatchRenameError.INVALID_COUNTER_PADDING)
    }
    return padding.toInt()
}

private fun renderRenameTemplate(
    tokens: List<RenameToken>, item: BatchRenameItem, index: Int, matcher: Matcher?, originalName: String
): String = buildString {
    for (token in tokens) {
        when (token) {
            is RenameToken.Literal -> append(token.value)
            is RenameToken.Group -> append(matcher!!.group(token.index).orEmpty())
            is RenameToken.Counter -> {
                val number = token.start + token.increment * BigInteger.valueOf(index.toLong())
                if (number.signum() < 0) append('-')
                append(number.abs().toString().padStart(token.padding, '0'))
            }
            is RenameToken.DateField -> {
                val date = Date(checkNotNull(item.dateMillis))
                val formatted = SimpleDateFormat(token.pattern, Locale.getDefault()).format(date)
                append(when (token.pattern) {
                    "y" -> formatted.takeLast(1)
                    "SS" -> formatted.padStart(3, '0').take(2)
                    "S" -> formatted.padStart(3, '0').take(1)
                    else -> formatted
                })
            }
            RenameToken.OriginalName -> append(originalName)
        }
    }
}

// Longest first: PowerRename distinguishes month $MM from minute $mm and uses 24-hour $hh.
private val RENAME_DATE_VARIABLES = linkedMapOf(
    "\$YYYY" to "yyyy", "\$MMMM" to "MMMM", "\$DDDD" to "EEEE",
    "\$MMM" to "MMM", "\$DDD" to "EEE", "\$fff" to "SSS",
    "\$YY" to "yy", "\$MM" to "MM", "\$DD" to "dd", "\$hh" to "HH",
    "\$mm" to "mm", "\$ss" to "ss", "\$ff" to "SS",
    "\$Y" to "y", "\$M" to "M", "\$D" to "d", "\$h" to "H",
    "\$m" to "m", "\$s" to "s", "\$f" to "S"
)
