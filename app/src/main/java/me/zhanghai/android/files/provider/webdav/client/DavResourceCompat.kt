/*
 * Copyright (c) 2024 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.webdav.client

import at.bitfire.dav4jvm.DavResource
import at.bitfire.dav4jvm.DavResourceAccessor
import at.bitfire.dav4jvm.QuotedStringUtils
import at.bitfire.dav4jvm.ResponseCallback
import at.bitfire.dav4jvm.exception.DavException
import at.bitfire.dav4jvm.exception.HttpException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.Pipe
import okio.buffer
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import me.zhanghai.android.files.provider.common.NetworkTransferContext
import okio.Buffer

@Throws(DavException::class, IOException::class)
fun DavResource.getCompat(accept: String, headers: Headers?): InputStream =
    NetworkTransferContext.wrapInput(get(accept, headers).also { checkStatus(it) }.body!!.byteStream())

@Throws(DavException::class, IOException::class)
fun DavResource.getRangeCompat(
    accept: String,
    offset: Long,
    size: Int,
    headers: Headers?
): InputStream =
    followRedirects {
        val request = Request.Builder().get().url(location)
        if (headers != null) {
            request.headers(headers)
        }
        request.header("Accept", accept)
        val lastIndex = offset + size - 1
        request.header("Range", "bytes=$offset-$lastIndex")
        httpClient.newCall(request.build()).execute()
    }
        .also {
            checkStatus(it)
            if (it.code != HttpURLConnection.HTTP_PARTIAL) {
                throw HttpException(it)
            }
        }
        .body!!.byteStream()

// This doesn't follow redirects since the request body is one-shot anyway.
@Throws(DavException::class, IOException::class)
fun DavResource.putCompat(
    ifETag: String? = null,
    ifScheduleTag: String? = null,
    ifNoneMatch: Boolean = false,
    headers: Map<String, String> = emptyMap(),
): OutputStream = putCompatInternal(ifETag, ifScheduleTag, ifNoneMatch, headers, null)

@Throws(DavException::class, IOException::class)
internal fun DavResource.putCompatWithReceipt(
    requestSha256: Boolean,
    onCompleted: (DavUploadReceipt) -> Unit
): OutputStream = putCompatInternal(
    headers = if (requestSha256) mapOf("X-Hash" to "sha256") else emptyMap(),
    onCompleted = onCompleted
)

@Throws(DavException::class, IOException::class)
private fun DavResource.putCompatInternal(
    ifETag: String? = null,
    ifScheduleTag: String? = null,
    ifNoneMatch: Boolean = false,
    headers: Map<String, String> = emptyMap(),
    onCompleted: ((DavUploadReceipt) -> Unit)?
): OutputStream {
    val transferControl = NetworkTransferContext.current
    transferControl?.checkCancelled()
    val pipe = Pipe(DEFAULT_BUFFER_SIZE.toLong())
    val uploadBodyCompleted = AtomicBoolean(false)
    val body = object : RequestBody() {
        override fun contentType(): MediaType? = null
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) {
            try {
                if (transferControl == null) {
                    sink.writeAll(pipe.source)
                    uploadBodyCompleted.set(true)
                } else {
                    val buffer = Buffer()
                    while (true) {
                        transferControl.checkCancelled()
                        val count = pipe.source.read(buffer, DEFAULT_BUFFER_SIZE.toLong())
                        if (count == -1L) break
                        transferControl.acquire(count.toInt())
                        sink.write(buffer, count)
                        sink.emit()
                    }
                    uploadBodyCompleted.set(true)
                }
            } finally {
                runCatching { pipe.source.close() }
            }
        }
    }
    val builder = Request.Builder().put(body).url(location)
    if (ifETag != null) {
        // only overwrite specific version
        builder.header("If-Match", QuotedStringUtils.asQuotedString(ifETag))
    }
    if (ifScheduleTag != null) {
        // only overwrite specific version
        builder.header("If-Schedule-Tag-Match", QuotedStringUtils.asQuotedString(ifScheduleTag))
    }
    if (ifNoneMatch) {
        // don't overwrite anything existing
        builder.header("If-None-Match", "*")
    }
    // Add custom headers
    for ((key, value) in headers) {
        builder.header(key, value)
    }
    val call = httpClient.newCall(builder.build())
    val exceptionRef = AtomicReference<IOException?>()
    val responseRef = AtomicReference<Response?>()
    val abortRequested = AtomicBoolean(false)
    val callbackLock = Any()
    val callbackLatch = CountDownLatch(1)
    call.enqueue(
        object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                synchronized(callbackLock) {
                    exceptionRef.compareAndSet(null, e)
                }
                try {
                    runCatching { pipe.cancel() }
                } finally {
                    callbackLatch.countDown()
                }
            }

            override fun onResponse(call: Call, response: Response) {
                val shouldClose = synchronized(callbackLock) {
                    if (abortRequested.get()) {
                        true
                    } else {
                        responseRef.set(response)
                        false
                    }
                }
                if (shouldClose) {
                    runCatching { response.close() }
                } else {
                    // Some servers respond without consuming the complete one-shot body. Closing
                    // the pipe releases a producer that may be blocked on its bounded buffer.
                    runCatching { pipe.cancel() }
                }
                callbackLatch.countDown()
            }
        }
    )
    val sinkOutput = pipe.sink.buffer().outputStream()
    val closed = AtomicBoolean(false)
    fun closeResponseQuietly() {
        responseRef.getAndSet(null)?.let { runCatching { it.close() } }
    }
    fun cancelUpload() {
        synchronized(callbackLock) {
            abortRequested.set(true)
        }
        call.cancel()
        runCatching { pipe.cancel() }
        closeResponseQuietly()
    }
    return object : OutputStream() {
        override fun write(b: Int) = sinkOutput.write(b)
        override fun write(b: ByteArray) = sinkOutput.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = sinkOutput.write(b, off, len)
        override fun flush() = sinkOutput.flush()

        override fun close() {
            if (!closed.compareAndSet(false, true)) return

            var closeFailure: IOException? = null
            try {
                sinkOutput.close()
            } catch (e: IOException) {
                closeFailure = e
            }
            val failureBeforeAbort = exceptionRef.get()
            val cancelledForCloseFailure = closeFailure != null && failureBeforeAbort == null
            if (cancelledForCloseFailure) {
                val shouldCancel = synchronized(callbackLock) {
                    if (responseRef.get() == null && exceptionRef.get() == null) {
                        abortRequested.set(true)
                        true
                    } else {
                        false
                    }
                }
                if (shouldCancel) {
                    call.cancel()
                    runCatching { pipe.cancel() }
                }
            }

            try {
                callbackLatch.await()
            } catch (e: InterruptedException) {
                cancelUpload()
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Interrupted waiting for DAV upload response")
                    .apply { initCause(e) }
            }

            val requestFailure = exceptionRef.get()
            if (failureBeforeAbort != null) {
                closeResponseQuietly()
                throw failureBeforeAbort
            }
            requestFailure?.let {
                closeResponseQuietly()
                if (cancelledForCloseFailure) throw closeFailure!!
                throw it
            }
            val response = responseRef.getAndSet(null)
            if (response == null) {
                cancelUpload()
                throw closeFailure ?: IOException("DAV upload completed without a response")
            }
            var completedReceipt: DavUploadReceipt? = null
            response.use {
                checkStatus(it)
                if (onCompleted != null) completedReceipt = DavUploadReceipt.parse(it.headers)
            }
            closeFailure?.let { throw it }
            if (onCompleted != null) {
                if (!uploadBodyCompleted.get()) {
                    throw IOException("DAV server responded before consuming the complete upload")
                }
                transferControl?.checkCancelled()
                onCompleted(checkNotNull(completedReceipt))
            }
        }
    }
}

enum class PatchSupport {
    NONE,
    APACHE,
    SABRE
}

@Throws(DavException::class, IOException::class)
fun DavResource.getPatchSupport(): PatchSupport {
    lateinit var patchSupport: PatchSupport
    options { davCapabilities, response ->
        patchSupport = when {
            response.headers["Server"]?.contains("Apache") == true &&
                "<http://apache.org/dav/propset/fs/1>" in davCapabilities ->
                PatchSupport.APACHE

            "sabredav-partialupdate" in davCapabilities -> PatchSupport.SABRE
            else -> PatchSupport.NONE
        }
    }
    return patchSupport
}

// https://sabre.io/dav/http-patch/
@Throws(DavException::class, IOException::class)
fun DavResource.patchCompat(
    buffer: ByteBuffer,
    offset: Long,
    ifETag: String? = null,
    ifScheduleTag: String? = null,
    ifNoneMatch: Boolean = false,
    callback: ResponseCallback
) {
    followRedirects {
        val builder = Request.Builder()
            .patch(buffer.toRequestBody("application/x-sabredav-partialupdate".toMediaType()))
            .url(location)
        val lastIndex = offset + buffer.remaining() - 1
        builder.header("X-Update-Range", "bytes=$offset-$lastIndex")
        if (ifETag != null) {
            // only overwrite specific version
            builder.header("If-Match", QuotedStringUtils.asQuotedString(ifETag))
        }
        if (ifScheduleTag != null) {
            // only overwrite specific version
            builder.header("If-Schedule-Tag-Match", QuotedStringUtils.asQuotedString(ifScheduleTag))
        }
        if (ifNoneMatch) {
            // don't overwrite anything existing
            builder.header("If-None-Match", "*")
        }
        httpClient.newCall(builder.build()).execute()
    }.use { response ->
        checkStatus(response)
        callback.onResponse(response)
    }
}

@Throws(DavException::class, IOException::class)
fun DavResource.putRangeCompat(
    buffer: ByteBuffer,
    offset: Long,
    ifETag: String? = null,
    ifScheduleTag: String? = null,
    ifNoneMatch: Boolean = false,
    callback: ResponseCallback
) {
    followRedirects {
        val builder = Request.Builder()
            .put(buffer.toRequestBody())
            .url(location)
        val lastIndex = offset + buffer.remaining() - 1
        builder.header("Range", "bytes=$offset-$lastIndex/*")
        if (ifETag != null) {
            // only overwrite specific version
            builder.header("If-Match", QuotedStringUtils.asQuotedString(ifETag))
        }
        if (ifScheduleTag != null) {
            // only overwrite specific version
            builder.header("If-Schedule-Tag-Match", QuotedStringUtils.asQuotedString(ifScheduleTag))
        }
        if (ifNoneMatch) {
            // don't overwrite anything existing
            builder.header("If-None-Match", "*")
        }
        httpClient.newCall(builder.build()).execute()
    }.use { response ->
        checkStatus(response)
        callback.onResponse(response)
    }
}

@Throws(HttpException::class)
private fun DavResource.checkStatus(response: Response) {
    DavResourceAccessor.checkStatus(this, response)
}

private fun DavResource.followRedirects(sendRequest: () -> Response): Response =
    DavResourceAccessor.followRedirects(this, sendRequest)

private fun ByteBuffer.toRequestBody(contentType: MediaType? = null): RequestBody {
    val contentLength = remaining().toLong()
    mark()
    return object : RequestBody() {
        override fun contentType() = contentType

        override fun contentLength(): Long = contentLength

        override fun writeTo(sink: BufferedSink) {
            reset()
            sink.write(this@toRequestBody)
        }
    }
}
