/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.ui

import android.app.Application
import android.content.res.Configuration
import android.system.ErrnoException
import android.system.OsConstants
import at.bitfire.dav4jvm.exception.ForbiddenException
import at.bitfire.dav4jvm.exception.UnauthorizedException
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.zip.ZipException
import java8.nio.file.AccessDeniedException
import java8.nio.file.NoSuchFileException
import me.zhanghai.android.files.provider.webdav.toFileSystemException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ErrorMessagesTest {
    @Test
    fun recognizesPermissionAndMissingFileThroughWrapperExceptions() {
        assertEquals(ErrorKind.PERMISSION_DENIED,
            ErrorMessages.describe(IOException("wrapper", AccessDeniedException("private"))).kind)
        assertEquals(ErrorKind.NOT_FOUND,
            ErrorMessages.describe(IOException("wrapper", NoSuchFileException("missing"))).kind)
        assertEquals(ErrorKind.PERMISSION_DENIED,
            ErrorMessages.describe(SecurityException("denied")).kind)
    }

    @Test
    fun distinguishesWebDavAuthenticationFromFolderPermissions() {
        val unauthorized = mock(UnauthorizedException::class.java).toFileSystemException("/remote")
        val forbidden = mock(ForbiddenException::class.java).toFileSystemException("/remote")
        assertEquals(ErrorKind.AUTHENTICATION, ErrorMessages.describe(unauthorized).kind)
        assertEquals(ErrorKind.PERMISSION_DENIED, ErrorMessages.describe(forbidden).kind)
    }

    @Test
    fun timeoutIsNotMisreportedAsAnInterruptedOrDamagedFile() {
        assertEquals(ErrorKind.TIMEOUT,
            ErrorMessages.describe(IOException("wrapper", SocketTimeoutException("timed out"))).kind)
        assertEquals(ErrorKind.CONNECTION,
            ErrorMessages.describe(UnknownHostException("private-server")).kind)
    }

    @Test
    fun distinguishesIncompleteCorruptAndUnsupportedContents() {
        assertEquals(ErrorKind.INCOMPLETE, ErrorMessages.describe(EOFException()).kind)
        assertEquals(ErrorKind.INCOMPLETE,
            ErrorMessages.describe(IOException("Truncated ZIP file")).kind)
        assertEquals(ErrorKind.CORRUPT,
            ErrorMessages.describe(ZipException("invalid entry CRC (expected 0x1)" )).kind)
        assertEquals(ErrorKind.UNSUPPORTED,
            ErrorMessages.describe(UnsupportedOperationException("codec")).kind)
    }

    @Test
    fun explainsStorageAndSafetyLimitsWithoutRecommendingBypassingThem() {
        assertEquals(ErrorKind.NO_SPACE,
            ErrorMessages.describe(IOException(ErrnoException("write", OsConstants.ENOSPC))).kind)
        assertEquals(ErrorKind.READ_ONLY,
            ErrorMessages.describe(IOException(ErrnoException("write", OsConstants.EROFS))).kind)
        assertEquals(ErrorKind.LIMIT_EXCEEDED,
            ErrorMessages.describe(IOException("Archive entry exceeds the maximum expanded size")).kind)
        assertEquals(ErrorKind.MEMORY, ErrorMessages.describe(OutOfMemoryError()).kind)
    }

    @Test
    fun fallbackUsesOperationSpecificDescriptionsWithoutRawJavaOrPaths() {
        val application = RuntimeEnvironment.getApplication()
        val failure = IllegalStateException("internal.class.Name: /private/path?token=secret")
        val image = ErrorMessages.describe(failure, ErrorContext.IMAGE)
        val directory = ErrorMessages.describe(failure, ErrorContext.DIRECTORY)
        assertNotEquals(image.titleRes, directory.titleRes)
        for (locale in listOf(Locale.ENGLISH, Locale.JAPANESE)) {
            val config = Configuration(application.resources.configuration).apply { setLocale(locale) }
            val context = application.createConfigurationContext(config)
            val text = ErrorMessages.message(context, failure, ErrorContext.IMAGE)
            assertTrue(text.isNotBlank())
            assertFalse(text.contains("IllegalStateException"))
            assertFalse(text.contains("/private/path"))
            assertFalse(text.contains("secret"))
        }
    }

    @Test
    fun nullCauseAndCyclicCauseHaveSafeFallbacks() {
        assertEquals(ErrorKind.UNKNOWN, ErrorMessages.describe(null).kind)
        val cyclic = object : IOException("cycle") {
            override val cause: Throwable get() = this
        }
        assertEquals(ErrorKind.UNKNOWN, ErrorMessages.describe(cyclic).kind)
        assertTrue(ErrorMessages.details(cyclic).contains("cycle"))
    }

    @Test
    fun technicalDetailsKeepUsefulCausesButRemoveUrlSecrets() {
        val failure = IOException(
            "Cannot read https://name:password@example.com/path?access_token=very-secret&ok=1",
            EOFException("entry was truncated")
        )
        val details = ErrorMessages.details(failure)
        assertTrue(details.contains("IOException"))
        assertTrue(details.contains("EOFException"))
        assertTrue(details.contains("entry was truncated"))
        assertFalse(details.contains("name:password"))
        assertFalse(details.contains("very-secret"))
        assertTrue(details.length <= 32 * 1024)
    }

    @Test
    fun diagnosticsAreBoundedEvenWithLargeMessages() {
        assertTrue(ErrorMessages.details(IOException("x".repeat(100_000))).length <= 32 * 1024)
    }
}
