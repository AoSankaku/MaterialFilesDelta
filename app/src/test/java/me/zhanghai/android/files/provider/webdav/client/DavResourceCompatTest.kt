/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.webdav.client

import at.bitfire.dav4jvm.DavResource
import at.bitfire.dav4jvm.exception.HttpException
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Interceptor
import okhttp3.Headers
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
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
        val callbackCount = AtomicInteger()
        val control = object : NetworkTransferControl {
            override fun checkCancelled() = Unit
            override fun acquire(bytes: Int) { throw java.io.InterruptedIOException("Cancelled quota") }
        }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            consumeUpload(chain)
            response(chain.request(), 201, TrackingResponseBody())
        }.build()
        val output = NetworkTransferContext.withControl(control) {
            resource(client).putCompatWithReceipt(true) { callbackCount.incrementAndGet() }
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val failed = executor.submit<Boolean> {
                try { output.use { it.write(ByteArray(1_000_000)) }; false }
                catch (_: IOException) { true }
            }.get(5, TimeUnit.SECONDS)
            assertTrue(failed)
            assertEquals(0, callbackCount.get())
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
    fun uploadReceiptArrivesExactlyOnceAfterSuccessfulClose() {
        val uploadedBytes = AtomicReference<ByteArray?>()
        val callbackCount = AtomicInteger()
        val receipt = AtomicReference<DavUploadReceipt?>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals("sha256", chain.request().header("X-Hash"))
            uploadedBytes.set(consumeUpload(chain))
            response(
                chain.request(), 201, TrackingResponseBody(),
                headers("X-Hash-SHA256", "A".repeat(64), "ETag", "\"stage-v1\"")
            )
        }.build()
        val output = resource(client).putCompatWithReceipt(requestSha256 = true) {
            callbackCount.incrementAndGet()
            receipt.set(it)
        }
        val content = byteArrayOf(1, 2, 3)
        output.write(content)

        assertEquals(0, callbackCount.get())
        output.close()
        output.close()

        assertArrayEquals(content, uploadedBytes.get())
        assertEquals(1, callbackCount.get())
        assertEquals("a".repeat(64), receipt.get()?.sha256)
        assertEquals("\"stage-v1\"", receipt.get()?.strongEntityTag?.rawValue)
    }

    @Test
    fun failedHttpStatusDoesNotDeliverUploadReceipt() {
        val callbackCount = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            consumeUpload(chain)
            response(chain.request(), 403, TrackingResponseBody(),
                headers("X-Hash-SHA256", "a".repeat(64), "ETag", "\"stage\""))
        }.build()
        val output = resource(client).putCompatWithReceipt(true) { callbackCount.incrementAndGet() }
        output.write(byteArrayOf(1))

        try {
            output.close()
        } catch (_: HttpException) {
        }

        assertEquals(0, callbackCount.get())
    }

    @Test
    fun earlySuccessfulResponseWithoutBodyConsumptionDoesNotDeliverReceipt() {
        val callbackCount = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            response(chain.request(), 201, TrackingResponseBody(),
                headers("X-Hash-SHA256", "a".repeat(64), "ETag", "\"stage\""))
        }.build()
        val output = resource(client).putCompatWithReceipt(true) { callbackCount.incrementAndGet() }

        var closeFailure: IOException? = null
        try {
            output.close()
        } catch (exception: IOException) {
            closeFailure = exception
        }

        assertNotNull("An early success must not be accepted as a complete upload", closeFailure)
        assertEquals(0, callbackCount.get())
    }

    @Test
    fun ordinaryPutRetainsSuccessSemanticsWhenServerRespondsBeforeConsumingBody() {
        val body = TrackingResponseBody()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            response(chain.request(), 201, body)
        }.build()
        val output = resource(client).putCompat()

        output.close()

        assertTrue("The response body must still close", body.closed)
    }

    @Test
    fun ordinaryPutDoesNotApplyReceiptCancellationGateAfterSuccessfulResponse() {
        val cancelled = AtomicBoolean(false)
        val control = object : NetworkTransferControl {
            override fun checkCancelled() {
                if (cancelled.get()) throw java.io.InterruptedIOException("Cancelled")
            }
            override fun acquire(bytes: Int) = Unit
        }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            consumeUpload(chain)
            response(chain.request(), 201, TrackingResponseBody { cancelled.set(true) })
        }.build()
        val output = NetworkTransferContext.withControl(control) {
            resource(client).putCompat()
        }
        output.write(byteArrayOf(1, 2, 3))

        output.close()

        assertTrue("The response closes after the ordinary PUT succeeds", cancelled.get())
    }

    @Test
    fun cancellationAfterResponseCloseDoesNotDeliverUploadReceipt() {
        val cancelled = AtomicBoolean(false)
        val callbackCount = AtomicInteger()
        val control = object : NetworkTransferControl {
            override fun checkCancelled() {
                if (cancelled.get()) throw java.io.InterruptedIOException("Cancelled")
            }
            override fun acquire(bytes: Int) = Unit
        }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            consumeUpload(chain)
            response(chain.request(), 201, TrackingResponseBody { cancelled.set(true) },
                headers("X-Hash-SHA256", "a".repeat(64), "ETag", "\"stage\""))
        }.build()
        val output = NetworkTransferContext.withControl(control) {
            resource(client).putCompatWithReceipt(true) { callbackCount.incrementAndGet() }
        }
        output.write(byteArrayOf(1, 2, 3))

        try {
            output.close()
        } catch (_: java.io.InterruptedIOException) {
        }

        assertEquals(0, callbackCount.get())
    }

    @Test
    fun uploadReceiptParserRejectsDuplicateMalformedAndConflictingHeaders() {
        val digest = "a".repeat(64)
        val duplicateHashes = Headers.Builder()
            .add("X-Hash-SHA256", digest).add("X-Hash-SHA256", digest).build()
        val commaHash = headers("X-Hash-SHA256", "$digest,$digest")
        val duplicateTags = Headers.Builder()
            .add("ETag", "\"v1\"").add("ETag", "\"v1\"").build()
        val conflictingTags = headers("ETag", "\"v1\"", "OC-Etag", "\"v2\"")

        assertNull(DavUploadReceipt.parse(duplicateHashes).sha256)
        assertNull(DavUploadReceipt.parse(commaHash).sha256)
        assertNull(DavUploadReceipt.parse(duplicateTags).strongEntityTag)
        assertNull(DavUploadReceipt.parse(conflictingTags).strongEntityTag)
    }

    @Test
    fun uploadReceiptParserAcceptsOnlyAValidSingleHashAndMatchingTagFallback() {
        val digest = "A".repeat(64)
        val fallback = DavUploadReceipt.parse(
            headers("X-Hash-SHA256", digest, "OC-Etag", "\"v1\"")
        )
        val matching = DavUploadReceipt.parse(
            headers("ETag", "\"v1\"", "OC-Etag", "\"v1\"")
        )
        val weak = DavUploadReceipt.parse(headers("ETag", "W/\"weak\""))

        assertEquals("a".repeat(64), fallback.sha256)
        assertEquals("\"v1\"", fallback.strongEntityTag?.rawValue)
        assertEquals("\"v1\"", matching.strongEntityTag?.rawValue)
        assertNull(weak.strongEntityTag)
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
        val callbackCount = AtomicInteger()
        val client = OkHttpClient.Builder()
            .addInterceptor(Interceptor { throw originalFailure })
            .build()
        val output = resource(client).putCompatWithReceipt(true) { callbackCount.incrementAndGet() }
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
            assertEquals(0, callbackCount.get())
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

    private fun response(
        request: Request,
        status: Int,
        body: ResponseBody,
        headers: Headers = Headers.Builder().build()
    ): Response =
        Response.Builder()
            .request(request)
            .protocol(OkHttpProtocol.HTTP_1_1)
            .code(status)
            .message(if (status == 201) "Created" else "Forbidden")
            .headers(headers)
            .body(body)
            .build()

    private fun headers(vararg nameValues: String): Headers = Headers.Builder().apply {
        nameValues.toList().chunked(2).forEach { (name, value) -> add(name, value) }
    }.build()

    private class TrackingResponseBody(private val onClose: () -> Unit = {}) : ResponseBody() {
        private val buffer = Buffer().writeUtf8("response body")
        @Volatile var closed = false
            private set

        override fun contentType() = null
        override fun contentLength() = buffer.size
        override fun source(): BufferedSource = buffer

        override fun close() {
            closed = true
            onClose()
            super.close()
        }
    }
}
