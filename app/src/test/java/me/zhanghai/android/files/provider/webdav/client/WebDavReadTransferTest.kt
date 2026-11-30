/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.webdav.client

import android.app.Application
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ClosedByInterruptException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java8.nio.channels.SeekableByteChannel
import java8.nio.file.StandardOpenOption
import me.zhanghai.android.files.provider.webdav.WebDavFileSystemProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class WebDavReadTransferTest {
    @Test fun sequentialReadsSizeAndEofAreServedByOneRequest() {
        DavFixture().use { server ->
            server.open().use { channel ->
                assertEquals(server.bytes.size.toLong(), channel.size())
                val destination = ByteBuffer.allocate(server.bytes.size)
                while (destination.hasRemaining()) {
                    assertTrue(channel.read(destination) > 0)
                    assertEquals(server.bytes.size.toLong(), channel.size())
                }
                assertEquals(-1, channel.read(ByteBuffer.allocate(1)))
                assertArrayEquals(server.bytes, destination.array())
            }
            assertEquals(listOf(DavRequest("GET", "bytes=0-", null)), server.requests)
        }
    }

    @Test fun backwardReadsWithinCacheReuseResponseAndSparseSeeksPinTheEntityTag() {
        DavFixture().use { server ->
            server.open().use { channel ->
                assertArrayEquals(server.bytes.copyOfRange(0, 65536), channel.readBytes(65536))
                channel.position(32)
                assertArrayEquals(server.bytes.copyOfRange(32, 96), channel.readBytes(64))
                assertEquals(1, server.requests.size)
                val far = 2 * 1024 * 1024
                channel.position(far.toLong())
                assertArrayEquals(server.bytes.copyOfRange(far, far + 32), channel.readBytes(32))
                server.etag = "\"updated\""
                channel.position(0)
                assertThrows(IOException::class.java) { channel.readBytes(32) }
            }
            assertEquals(
                listOf(
                    DavRequest("GET", "bytes=0-", null),
                    DavRequest("GET", "bytes=2097152-", "\"initial\""),
                    DavRequest("GET", "bytes=0-", "\"initial\"")
                ), server.requests
            )
        }
    }

    @Test fun rejectsContentRangeThatStartsAtTheWrongOffset() {
        DavFixture().use { server ->
            server.shiftRange = true
            server.open().use { channel ->
                channel.position(4096)
                val buffer = ByteBuffer.allocate(32)
                assertThrows(IOException::class.java) { channel.read(buffer) }
                assertEquals(0, buffer.position())
                assertEquals(4096L, channel.position())
            }
        }
    }

    @Test fun probesLengthOnceWhenSabreDavOmitsContentRangeOn416() {
        DavFixture().use { server ->
            server.open().use { channel ->
                val size = server.bytes.size.toLong()
                channel.position(size)
                assertEquals(-1, channel.read(ByteBuffer.allocate(1)))
                assertEquals(size, channel.size())
                channel.position(9)
                assertArrayEquals(server.bytes.copyOfRange(9, 17), channel.readBytes(8))
            }
            assertEquals(
                listOf(
                    DavRequest("GET", "bytes=${server.bytes.size}-", null),
                    DavRequest("PROPFIND", null, null),
                    DavRequest("GET", "bytes=9-", "\"initial\"")
                ), server.requests
            )
        }
    }

    @Test fun closeCancelsABlockedRangeRequest() = verifyCancellation(
        waitForBody = false, IOException::class.java
    ) { channel, _ -> channel.close() }

    @Test fun interruptCancelsABlockedRangeRequest() = verifyCancellation(
        waitForBody = false, ClosedByInterruptException::class.java
    ) { _, reader -> reader.interrupt() }

    @Test fun interruptCancelsABlockedRangeBody() = verifyCancellation(
        waitForBody = true, ClosedByInterruptException::class.java
    ) { _, reader -> reader.interrupt() }

    private fun verifyCancellation(
        waitForBody: Boolean,
        expectedError: Class<out IOException>,
        cancel: (SeekableByteChannel, Thread) -> Unit
    ) {
        DavFixture().use { server ->
            val requesting = CountDownLatch(1)
            val releaseServer = CountDownLatch(1)
            val stall: () -> Unit = {
                requesting.countDown()
                releaseServer.await(10, TimeUnit.SECONDS)
            }
            if (waitForBody) server.beforeBody = stall else server.beforeSending = stall
            val executor = Executors.newFixedThreadPool(2)
            try {
                server.open().use { channel ->
                    if (waitForBody) assertEquals(server.bytes.size.toLong(), channel.size())
                    val reader = AtomicReference<Thread>()
                    val reading = executor.submit<Throwable?> {
                        reader.set(Thread.currentThread())
                        runCatching { channel.readBytes(32) }.exceptionOrNull()
                    }
                    assertTrue(requesting.await(5, TimeUnit.SECONDS))
                    if (waitForBody) {
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (reader.get()?.stackTrace?.none { it.methodName == "readIntoCache" } !=
                            false) {
                            check(System.nanoTime() < deadline) { "Body read did not start" }
                            Thread.sleep(5)
                        }
                    }
                    executor.submit { cancel(channel, checkNotNull(reader.get())) }
                        .get(3, TimeUnit.SECONDS)
                    val error = reading.get(3, TimeUnit.SECONDS)
                    assertTrue("Unexpected error $error", expectedError.isInstance(error))
                    assertFalse(channel.isOpen)
                }
            } finally {
                releaseServer.countDown()
                executor.shutdownNow()
            }
        }
    }

    private fun SeekableByteChannel.readBytes(count: Int): ByteArray {
        val buffer = ByteBuffer.allocate(count)
        while (buffer.hasRemaining()) assertTrue(read(buffer) > 0)
        return buffer.array()
    }

    private data class DavRequest(val method: String, val range: String?, val ifMatch: String?)

    private class DavFixture : AutoCloseable {
        val bytes = ByteArray(3 * 1024 * 1024 + 32) { (it * 13 xor (it shr 9)).toByte() }
        val requests = CopyOnWriteArrayList<DavRequest>()
        @Volatile var etag = "\"initial\""
        @Volatile var shiftRange = false
        @Volatile var beforeSending: (() -> Unit)? = null
        @Volatile var beforeBody: (() -> Unit)? = null
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val executor = Executors.newCachedThreadPool()
        private val previousAuthenticator = runCatching { Client.authenticator }.getOrNull()
        private val authority = Authority(Protocol.DAV, "127.0.0.1", server.address.port, "reader")
        private val fileSystem = WebDavFileSystemProvider.getOrNewFileSystem(authority)

        init {
            Client.authenticator = object : Authenticator {
                override fun getAuthentication(authority: Authority): Authentication? =
                    if (authority == this@DavFixture.authority) NoneAuthentication
                    else previousAuthenticator?.getAuthentication(authority)
            }
            server.executor = executor
            server.createContext(FILE) { exchange ->
                try {
                    handle(exchange)
                } catch (_: IOException) {
                    // Deliberately seeking and cancelling can disconnect a response body.
                } finally {
                    exchange.close()
                }
            }
            server.start()
        }

        fun open(): SeekableByteChannel = WebDavFileSystemProvider.newByteChannel(
            fileSystem.getPath(FILE), setOf(StandardOpenOption.READ)
        )

        private fun handle(exchange: HttpExchange) {
            val request = DavRequest(
                exchange.requestMethod, exchange.requestHeaders.getFirst("Range"),
                exchange.requestHeaders.getFirst("If-Match")
            )
            requests += request
            beforeSending?.invoke()
            when (request.method) {
                "GET" -> {
                    if (request.ifMatch != null && request.ifMatch != etag) {
                        exchange.sendResponseHeaders(412, -1)
                        return
                    }
                    val offset = checkNotNull(request.range).removePrefix("bytes=")
                        .substringBefore('-').toLong()
                    if (offset >= bytes.size) {
                        exchange.sendResponseHeaders(416, -1)
                        return
                    }
                    val start = offset.toInt() + if (shiftRange) 1 else 0
                    exchange.responseHeaders.set("ETag", etag)
                    exchange.responseHeaders.set("Content-Range", "bytes $start-${bytes.lastIndex}/${bytes.size}")
                    val length = bytes.size - start
                    exchange.sendResponseHeaders(206, length.toLong())
                    beforeBody?.invoke()
                    exchange.responseBody.use { it.write(bytes, start, length) }
                }
                "PROPFIND" -> {
                    exchange.requestBody.use { it.readBytes() }
                    val response = """
                        <d:multistatus xmlns:d="DAV:"><d:response><d:href>$FILE</d:href>
                        <d:propstat><d:prop><d:getcontentlength>${bytes.size}</d:getcontentlength>
                        <d:getetag>$etag</d:getetag></d:prop><d:status>HTTP/1.1 200 OK</d:status>
                        </d:propstat></d:response></d:multistatus>
                    """.trimIndent().toByteArray()
                    exchange.responseHeaders.set("Content-Type", "application/xml")
                    exchange.sendResponseHeaders(207, response.size.toLong())
                    exchange.responseBody.use { it.write(response) }
                }
                else -> exchange.sendResponseHeaders(405, -1)
            }
        }

        override fun close() {
            Client.authenticator = previousAuthenticator ?: NoCredentials
            fileSystem.close()
            server.stop(0)
            executor.shutdownNow()
        }

        private object NoCredentials : Authenticator {
            override fun getAuthentication(authority: Authority): Authentication? = null
        }
    }

    private companion object {
        const val FILE = "/remote.php/dav/files/reader/file.bin"
    }
}
