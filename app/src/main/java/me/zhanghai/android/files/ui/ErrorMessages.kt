/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.ui

import android.content.Context
import android.system.ErrnoException
import android.system.OsConstants
import androidx.annotation.StringRes
import at.bitfire.dav4jvm.exception.UnauthorizedException
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.CharacterCodingException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException
import java.util.zip.ZipException
import javax.net.ssl.SSLException
import java8.nio.file.AccessDeniedException
import java8.nio.file.ClosedFileSystemException
import java8.nio.file.DirectoryNotEmptyException
import java8.nio.file.FileAlreadyExistsException
import java8.nio.file.NoSuchFileException
import java8.nio.file.NotDirectoryException
import me.zhanghai.android.files.R
import me.zhanghai.android.files.provider.archive.ArchivePasswordRequiredException
import me.zhanghai.android.files.provider.common.InvalidFileNameException
import me.zhanghai.android.files.provider.common.IsDirectoryException
import me.zhanghai.android.files.provider.common.ReadOnlyFileSystemException
import me.zhanghai.android.files.provider.linux.syscall.SyscallException

enum class ErrorContext { IMAGE, VIDEO, TEXT, DIRECTORY, PROPERTIES, FILE_OPERATION }

enum class ErrorKind {
    PERMISSION_DENIED, NOT_FOUND, TIMEOUT, CONNECTION, SECURE_CONNECTION,
    AUTHENTICATION, INCOMPLETE, CORRUPT, UNSUPPORTED, MEMORY, NO_SPACE,
    READ_ONLY, LIMIT_EXCEEDED, ALREADY_EXISTS, NOT_EMPTY, INVALID_NAME,
    INVALID_LOCATION, STORAGE_UNAVAILABLE, ENCODING, INTERRUPTED, UNKNOWN
}

data class ErrorPresentation(
    val kind: ErrorKind,
    @StringRes val titleRes: Int,
    @StringRes val messageRes: Int
)

/** Keeps ordinary error explanations separate from optional diagnostic information. */
object ErrorMessages {
    private const val MAX_CAUSES = 16
    private const val MAX_DETAILS_LENGTH = 32 * 1024
    private val urlCredentials = Regex("(?i)([a-z][a-z0-9+.-]*://)[^\\s/@]+@")
    private val querySecrets = Regex(
        "(?i)([?&](?:access_token|refresh_token|id_token|token|password|secret|api_key|apikey|authorization)=)[^&#\\s]*"
    )
    private val authorization = Regex("(?i)\\b(Bearer|Basic)\\s+[A-Za-z0-9+/=._~-]+")

    fun describe(error: Throwable?, operation: ErrorContext = ErrorContext.FILE_OPERATION): ErrorPresentation {
        val causes = causes(error)
        val errnos = causes.mapNotNull {
            when (it) {
                is ErrnoException -> it.errno
                is SyscallException -> it.errno
                else -> null
            }
        }
        val messages = causes.mapNotNull { it.message?.take(4096)?.lowercase(Locale.ROOT) }
        fun mentions(vararg parts: String): Boolean = messages.any { message -> parts.any(message::contains) }
        val kind = when {
            // WebDAV wraps both HTTP 401 and 403 in AccessDeniedException.
            causes.any { it is UnauthorizedException } -> ErrorKind.AUTHENTICATION
            causes.any { it is AccessDeniedException || it is SecurityException } ||
                errnos.any { it == OsConstants.EACCES || it == OsConstants.EPERM } -> ErrorKind.PERMISSION_DENIED
            causes.any { it is NoSuchFileException || it is FileNotFoundException } ||
                OsConstants.ENOENT in errnos -> ErrorKind.NOT_FOUND
            causes.any { it is SocketTimeoutException || it is TimeoutException } -> ErrorKind.TIMEOUT
            causes.any { it is SSLException } -> ErrorKind.SECURE_CONNECTION
            causes.any { it is UnknownHostException || it is ConnectException || it is NoRouteToHostException } -> ErrorKind.CONNECTION
            causes.any { it is ArchivePasswordRequiredException } || mentions(
                "401 unauthorized", "authentication failed", "exhausted available authentication methods"
            ) -> ErrorKind.AUTHENTICATION
            causes.any { it is OutOfMemoryError } || OsConstants.ENOMEM in errnos -> ErrorKind.MEMORY
            OsConstants.ENOSPC in errnos -> ErrorKind.NO_SPACE
            causes.any { it is ReadOnlyFileSystemException || it is java8.nio.file.ReadOnlyFileSystemException } ||
                OsConstants.EROFS in errnos -> ErrorKind.READ_ONLY
            causes.any { it is FileAlreadyExistsException } || OsConstants.EEXIST in errnos -> ErrorKind.ALREADY_EXISTS
            causes.any { it is DirectoryNotEmptyException } || OsConstants.ENOTEMPTY in errnos -> ErrorKind.NOT_EMPTY
            causes.any { it is InvalidFileNameException } -> ErrorKind.INVALID_NAME
            causes.any { it is NotDirectoryException || it is IsDirectoryException } -> ErrorKind.INVALID_LOCATION
            causes.any { it is ClosedFileSystemException } || errnos.any {
                it == OsConstants.ENODEV || it == OsConstants.ENXIO || it == OsConstants.ESTALE
            } -> ErrorKind.STORAGE_UNAVAILABLE
            OsConstants.EFBIG in errnos || mentions(
                "maximum expanded size", "total expanded size", "too many entries",
                "too many indexed paths", "metadata size limit", "entry name is too long", "entry path is too deep"
            ) -> ErrorKind.LIMIT_EXCEEDED
            causes.any { it is EOFException } || mentions(
                "truncated", "unexpected eof", "unexpected end of", "premature end", "zip archive contains no complete entries"
            ) -> ErrorKind.INCOMPLETE
            mentions("invalid entry crc", "invalid zip entry crc", "crc mismatch", "crc error", "checksum mismatch", "corrupt archive") -> ErrorKind.CORRUPT
            causes.any { it is UnsupportedOperationException } || mentions(
                "unsupported compression", "unsupported feature", "invalid compression method", "unsupported image format"
            ) -> ErrorKind.UNSUPPORTED
            causes.any { it is ZipException } -> ErrorKind.CORRUPT
            causes.any { it is CharacterCodingException } -> ErrorKind.ENCODING
            causes.any { it is CancellationException || it is InterruptedException || it is InterruptedIOException } -> ErrorKind.INTERRUPTED
            else -> ErrorKind.UNKNOWN
        }
        return ErrorPresentation(kind, title(operation), explanation(kind, operation))
    }

    fun message(context: Context, error: Throwable?, operation: ErrorContext = ErrorContext.FILE_OPERATION): String =
        context.getString(describe(error, operation).messageRes)

    /** Bounds diagnostic work and removes credentials before text reaches the screen or clipboard. */
    fun details(error: Throwable): String {
        val text = StringBuilder()
        var truncated = false
        fun append(value: String) {
            val safeValue = redact(value)
            val remaining = MAX_DETAILS_LENGTH - text.length
            text.append(safeValue, 0, minOf(remaining, safeValue.length))
            if (safeValue.length > remaining) truncated = true
        }
        val chain = causes(error)
        for ((index, cause) in chain.withIndex()) {
            if (text.length >= MAX_DETAILS_LENGTH) break
            append(if (index == 0) "" else "Caused by: ")
            append(cause.javaClass.name + (cause.message?.let { ": $it" } ?: "") + "\n")
            val frames = cause.stackTrace
            for (frame in frames.take(64)) append("\tat $frame\n")
            if (frames.size > 64) append("\t… ${frames.size - 64} more frames\n")
            for (suppressed in cause.suppressed.take(4)) {
                append("Suppressed: ${suppressed.javaClass.name}: ${suppressed.message.orEmpty()}\n")
            }
        }
        if (truncated) {
            val suffix = "\n… (details truncated)"
            return text.take(MAX_DETAILS_LENGTH - suffix.length).toString() + suffix
        }
        return text.toString()
    }

    private fun redact(value: String): String = value
        .replace(urlCredentials) { "${it.groupValues[1]}[redacted]@" }
        .replace(querySecrets) { "${it.groupValues[1]}[redacted]" }
        .replace(authorization) { "${it.groupValues[1]} [redacted]" }

    private fun causes(error: Throwable?): List<Throwable> {
        val result = ArrayList<Throwable>()
        val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current = error
        while (current != null && result.size < MAX_CAUSES && visited.add(current)) {
            result += current
            current = current.cause
        }
        return result
    }

    @StringRes
    private fun title(operation: ErrorContext): Int = when (operation) {
        ErrorContext.IMAGE -> R.string.user_error_title_image
        ErrorContext.VIDEO -> R.string.user_error_title_video
        ErrorContext.TEXT -> R.string.user_error_title_text
        ErrorContext.DIRECTORY -> R.string.user_error_title_directory
        ErrorContext.PROPERTIES -> R.string.user_error_title_properties
        ErrorContext.FILE_OPERATION -> R.string.user_error_title_operation
    }

    @StringRes
    private fun explanation(kind: ErrorKind, operation: ErrorContext): Int = when (kind) {
        ErrorKind.PERMISSION_DENIED -> R.string.user_error_permission
        ErrorKind.NOT_FOUND -> R.string.user_error_not_found
        ErrorKind.TIMEOUT -> R.string.user_error_timeout
        ErrorKind.CONNECTION -> R.string.user_error_connection
        ErrorKind.SECURE_CONNECTION -> R.string.user_error_secure_connection
        ErrorKind.AUTHENTICATION -> R.string.user_error_authentication
        ErrorKind.INCOMPLETE -> R.string.user_error_incomplete
        ErrorKind.CORRUPT -> R.string.user_error_corrupt
        ErrorKind.UNSUPPORTED -> R.string.user_error_unsupported
        ErrorKind.MEMORY -> R.string.user_error_memory
        ErrorKind.NO_SPACE -> R.string.user_error_no_space
        ErrorKind.READ_ONLY -> R.string.user_error_read_only
        ErrorKind.LIMIT_EXCEEDED -> R.string.user_error_limit
        ErrorKind.ALREADY_EXISTS -> R.string.user_error_already_exists
        ErrorKind.NOT_EMPTY -> R.string.user_error_not_empty
        ErrorKind.INVALID_NAME -> R.string.user_error_invalid_name
        ErrorKind.INVALID_LOCATION -> R.string.user_error_invalid_location
        ErrorKind.STORAGE_UNAVAILABLE -> R.string.user_error_storage_unavailable
        ErrorKind.ENCODING -> R.string.user_error_encoding
        ErrorKind.INTERRUPTED -> R.string.user_error_interrupted
        ErrorKind.UNKNOWN -> if (operation == ErrorContext.IMAGE || operation == ErrorContext.VIDEO) {
            R.string.user_error_unknown_media
        } else {
            R.string.user_error_unknown
        }
    }
}
