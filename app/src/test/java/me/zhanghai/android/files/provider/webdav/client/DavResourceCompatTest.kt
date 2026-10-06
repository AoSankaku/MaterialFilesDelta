/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.webdav.client

import at.bitfire.dav4jvm.DavResource
import at.bitfire.dav4jvm.exception.HttpException
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol as OkHttpProtocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import okio.BufferedSource
import me.zhanghai.android.files.provider.common.NetworkTransferContext
import me.zhanghai.android.files.provider.common.NetworkTransferControl
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DavResourceCompatTest {
    @Test
    fun asynchronousUploadRetainsCapturedControlAfterScopeExits() {
        val total = AtomicInteger()
        val threadNames = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val control = object : NetworkTransferControl {
            override fun checkCancelled() = Unit
            override fun acquire(bytes: Int) { total.addAndGet(bytes); threadNames += Thread.currentThread().name }
        }
        val uploaded = AtomicReference<ByteArray?>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            uploaded.set(consumeUpload(chain))
            response(chain.request(), 201, TrackingResponseBody())
        }.build()
        val output = NetworkTransferContext.withControl(control) { resource(client).putCompat() }
        assertEquals(null, NetworkTransferContext.current)
        val content = ByteArray(128 * 1024) { it.toByte() }
        output.use { it.write(content) }
        assertArrayEquals(content, uploaded.get())
        assertEquals(content.size, total.get())
        assertTrue(threadNames.none { it == Thread.currentThread().name })
    }

    @Test
    fun downloadControlIsBoundedAndScopeRestoresAfterFailure() {
        var total = 0
        val control = object : NetworkTransferControl {
            override fun checkCancelled() = Unit
            override fun acquire(bytes: Int) { assertTrue(bytes <= 64 * 1024); total += bytes }
        }
        val content = ByteArray(200_000)
        lateinit var input: java.io.InputStream
        try {
            NetworkTransferContext.withControl(control) {
                input = NetworkTransferContext.wrapInput(content.inputStream())
                throw IOException("Scope exit")
            }
        } catch (_: IOException) { }
        assertEquals(null, NetworkTransferContext.current)
        assertArrayEquals(content, input.use { it.readBytes() })
        assertEquals(content.size, total)
    }

    @Test
    fun cancelledPumpUnblocksLargeProducer() {
        val control = object : NetworkTransferControl {
            override fun checkCancelled() = Unit
            override fun acquire(bytes: Int) { throw java.io.InterruptedIOException("Cancelled quota") }
        }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            consumeUpload(chain)
            response(chain.request(), 201, TrackingResponseBody())
        }.build()
        val output = NetworkTransferContext.withControl(control) { resource(client).putCompat() }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val failed = executor.submit<Boolean> {
                try { output.use { it.write(ByteArray(1_000_000)) }; false }
                catch (_: IOException) { true }
            }.get(5, TimeUnit.SECONDS)
            assertTrue(failed)
        } finally { executor.shutdownNow() }
    }

    @Test
    fun putClosesResponseAfterSuccessfulUploadAndIsIdempotent() {
        val expectedBytes = byteArrayOf(1, 2, 3, 4)
        val uploadedBytes = AtomicReference<ByteArray?>()
        val body = TrackingResponseBody()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                uploadedBytes.set(consumeUpload(chain))
                response(chain.request(), 201, body)
            }
            .build()

        val output = resource(client).putCompat()
        output.write(expectedBytes)
        output.close()
        output.close()

        assertArrayEquals(expectedBytes, uploadedBytes.get())
        assertTrue("The response body must be closed after upload", body.closed)
    }

    @Test
    fun putClosesResponseBodyWhenStatusValidationFails() {
        val body = TrackingResponseBody()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                consumeUpload(chain)
                response(chain.request(), 403, body)
            }
            .build()

        val output = resource(client).putCompat()
        output.write(byteArrayOf(5, 6))
        var failure: Throwable? = null
        try {
            output.close()
        } catch (e: Exception) {
            failure = e
        }

        assertTrue("A forbidden upload must report its HTTP status", failure is HttpException)
        assertTrue("The response body must close even when status validation throws", body.closed)
    }

    @Test
    fun earlyHttpFailureWithoutConsumingUploadUnblocksProducerAndPreservesStatus() {
        val body = TrackingResponseBody()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain -> response(chain.request(), 403, body) }
            .build()
        val output = resource(client).putCompat()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Pair<IOException?, Throwable?>> {
                var writeFailure: IOException? = null
                try {
                    output.write(ByteArray(4 * 1024 * 1024))
                } catch (e: IOException) {
                    writeFailure = e
                }
                var closeFailure: Throwable? = null
                try {
                    output.close()
                } catch (e: Throwable) {
                    closeFailure = e
                }
                writeFailure to closeFailure
            }.get(5, TimeUnit.SECONDS)

            assertNotNull("The early response must release the blocked producer", result.first)
            assertTrue("The server's HTTP error must be preserved", result.second is HttpException)
            assertTrue("The response body must close after status validation", body.closed)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun earlyRequestFailureUnblocksLargeProducerAndPreservesOriginalFailure() {
        val originalFailure = IOException("synthetic upload connection failure")
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { throw originalFailure })
            .build()
        val output = resource(client).putCompat()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Pair<IOException?, Throwable?>> {
                var writeFailure: IOException? = null
                try {
                    output.write(ByteArray(4 * 1024 * 1024))
                } catch (e: IOException) {
                    writeFailure = e
                }
                var closeFailure: Throwable? = null
                try {
                    output.close()
                } catch (e: Throwable) {
                    closeFailure = e
                }
                writeFailure to closeFailure
            }.get(5, TimeUnit.SECONDS)

            assertNotNull("The canceled pipe should release the blocked producer", result.first)
            assertTrue("Closing should report the original request failure", result.second is IOException)
            assertEquals(originalFailure.message, result.second?.message)
        } finally {
            executor.shutdownNow()
        }
    }

    private fun resource(client: OkHttpClient): DavResource =
        DavResource(
            client.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build(),
            "http://127.0.0.1/upload".toHttpUrl()
        )

    private fun consumeUpload(chain: Interceptor.Chain): ByteArray {
        val body = checkNotNull(chain.request().body)
        val buffer = Buffer()
        body.writeTo(buffer)
        return buffer.readByteArray()
    }

    private fun response(request: Request, status: Int, body: ResponseBody): Response =
        Response.Builder()
            .request(request)
            .protocol(OkHttpProtocol.HTTP_1_1)
            .code(status)
            .message(if (status == 201) "Created" else "Forbidden")
            .body(body)
            .build()

    private class TrackingResponseBody : ResponseBody() {
        private val buffer = Buffer().writeUtf8("response body")
        @Volatile var closed = false
            private set

        override fun contentType() = null
        override fun contentLength() = buffer.size
        override fun source(): BufferedSource = buffer

        override fun close() {
            closed = true
            super.close()
        }
    }
}
