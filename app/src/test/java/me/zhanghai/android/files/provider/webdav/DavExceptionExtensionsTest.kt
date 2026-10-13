/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.webdav

import java.io.IOException
import java.net.UnknownHostException
import java8.nio.file.FileSystemException
import me.zhanghai.android.files.provider.webdav.client.DavIOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class DavExceptionExtensionsTest {
    @Test
    fun davIoExceptionConversionPreservesOriginalCauseAndPaths() {
        val unknownHost = UnknownHostException("nextcloud.test")
        val original = IOException("WebDAV request failed", unknownHost)

        val mapped = DavIOException(original).toFileSystemException("/left/path", "/right/path")

        assertEquals("/left/path", mapped.file)
        assertEquals("/right/path", mapped.otherFile)
        assertEquals("WebDAV request failed", mapped.reason)
        assertSame(original, mapped.cause)
        assertSame(unknownHost, mapped.cause?.cause)
    }
}
