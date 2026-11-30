/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.webdav.client

import at.bitfire.dav4jvm.DavResource
import at.bitfire.dav4jvm.DavResourceAccessor
import at.bitfire.dav4jvm.exception.DavException
import at.bitfire.dav4jvm.property.webdav.GetContentLength
import at.bitfire.dav4jvm.property.webdav.GetETag
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.NonWritableChannelException
import java.nio.channels.spi.AbstractInterruptibleChannel
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import java8.nio.channels.SeekableByteChannel
import kotlin.concurrent.withLock
import me.zhanghai.android.files.provider.webdav.StrongEntityTag
import me.zhanghai.android.files.provider.webdav.toFileSystemException
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response

/** Keeps a single range response open while its bytes are read in order. */
internal class ReadFileByteChannel(
    private val resource: DavResource,
    private val path: String
) : AbstractInterruptibleChannel(), SeekableByteChannel {
    private val lock = ReentrantLock()
    private val rangeCall = AtomicReference<Call?>()
    private val metadataCall = AtomicReference<Call?>()
    private var position = 0L
    private var fileSize: Long? = null
    private var entityTag: StrongEntityTag? = null
    private var range: Range? = null
    private var cache: ByteArray? = null
    private var cacheStart = 0L
    private var cacheSize = 0

    override fun position(): Long = withChannelLock { position }

    override fun position(newPosition: Long): SeekableByteChannel = apply {
        require(newPosition >= 0)
        withChannelLock { position = newPosition }
    }

    override fun size(): Long = withChannelLock {
        fileSize ?: interruptibleIo({ true }) {
            restartRange()
            checkNotNull(fileSize)
        }
    }

    override fun write(src: ByteBuffer): Int {
        ensureOpen()
        throw NonWritableChannelException()
    }

    override fun truncate(size: Long): SeekableByteChannel {
        ensureOpen()
        throw NonWritableChannelException()
    }

    override fun read(dst: ByteBuffer): Int = withChannelLock {
        if (!dst.hasRemaining()) return 0
        require(!dst.isReadOnly)
        interruptibleIo({ it > 0 }) { readBytes(dst) }
    }

    private fun readBytes(dst: ByteBuffer): Int {
        if (position < cacheStart || position - cacheStart >= cacheSize) {
            if (fileSize?.let { position >= it } == true) return -1
            readIntoCache(dst.remaining())
            if (cacheSize == 0) return -1
        }
        val offset = (position - cacheStart).toInt()
        val count = minOf(dst.remaining(), cacheSize - offset)
        dst.put(checkNotNull(cache), offset, count)
        position += count
        return count
    }

    private fun readIntoCache(maxBytes: Int) {
        if (position != cacheStart + cacheSize || range == null) restartRange()
        val current = range ?: return
        val buffer = cache ?: ByteArray(CACHE_SIZE).also { cache = it }
        if (cacheSize == buffer.size) {
            cacheStart = position
            cacheSize = 0
        }
        val length = minOf(maxBytes.toLong(), (buffer.size - cacheSize).toLong(),
            current.endExclusive - position).toInt()
        try {
            val count = current.body.read(buffer, cacheSize, length)
            ensureOpen()
            if (count <= 0) throw EOFException("Incomplete WebDAV range response")
            cacheSize += count
            if (position + count == current.endExclusive) closeRange()
        } catch (e: IOException) {
            closeRange()
            throw e
        }
    }

    private fun restartRange() {
        closeRange()
        cacheStart = position
        cacheSize = 0
        openRange(position)
    }

    private fun openRange(offset: Long) {
        val response = try {
            DavResourceAccessor.followRedirects(resource) {
                val request = Request.Builder().url(resource.location)
                    .header("Accept", "*/*")
                    .header("Accept-Encoding", "identity")
                    .header("Range", "bytes=$offset-")
                entityTag?.let { request.header("If-Match", it.rawValue) }
                val call = resource.httpClient.newCall(request.build())
                trackCall(rangeCall, call)
                call.execute()
            }
        } catch (e: DavException) {
            rangeCall.set(null)
            throw e.toFileSystemException(path)
        } catch (e: IOException) {
            rangeCall.set(null)
            throw e
        }

        try {
            ensureOpen()
            if (response.code == HTTP_RANGE_NOT_SATISFIABLE) {
                val header = response.header("Content-Range")
                val total = if (header == null) {
                    // Some DAV servers (including SabreDAV) omit Content-Range on 416.
                    response.close()
                    readMetadata()
                } else {
                    UNSATISFIED_RANGE.matchEntire(header)?.groupValues?.get(1)?.toLongOrNull()
                        ?: throw IOException("Invalid WebDAV unsatisfied range")
                }
                if (offset < total) throw IOException("WebDAV rejected a satisfiable range")
                rememberVersion(total, response.header("ETag"))
                return
            }
            DavResourceAccessor.checkStatus(resource, response)
            if (response.header("Content-Encoding")?.equals("identity", ignoreCase = true) == false) {
                throw IOException("Unexpected content encoding in WebDAV range response")
            }
            val body = response.body ?: throw IOException("Missing WebDAV range response body")
            val bodyLength = body.contentLength()
            val end = when (response.code) {
                HttpURLConnection.HTTP_PARTIAL -> {
                    val header = response.header("Content-Range").orEmpty()
                    val match = CONTENT_RANGE.matchEntire(header)
                        ?: throw IOException("Invalid WebDAV Content-Range")
                    val start = match.groupValues[1].toLongOrNull()
                    val last = match.groupValues[2].toLongOrNull()
                    val totalText = match.groupValues[3]
                    val total = if (totalText == "*") {
                        fileSize ?: readMetadata()
                    } else {
                        totalText.toLongOrNull() ?: throw IOException("Invalid WebDAV file size")
                    }
                    if (start != offset || last == null || last < offset || last >= total ||
                        (bodyLength >= 0 && bodyLength != last - offset + 1)) {
                        throw IOException("WebDAV returned a different range")
                    }
                    rememberVersion(total, response.header("ETag"))
                    last + 1
                }
                HttpURLConnection.HTTP_OK -> {
                    if (offset != 0L || response.header("Content-Range") != null) {
                        throw IOException("WebDAV server ignored the requested range")
                    }
                    val total = bodyLength.takeIf { it >= 0 } ?: fileSize ?: readMetadata()
                    rememberVersion(total, response.header("ETag"))
                    total
                }
                else -> throw IOException("Unexpected WebDAV status ${response.code}")
            }
            if (end != offset) range = Range(response, body.byteStream(), end)
        } catch (e: DavException) {
            throw e.toFileSystemException(path)
        } finally {
            if (range == null) {
                response.close()
                rangeCall.set(null)
            }
        }
    }

    private fun readMetadata(): Long {
        val metadataClient = resource.httpClient.newBuilder().addInterceptor { chain ->
            trackCall(metadataCall, chain.call())
            chain.proceed(chain.request())
        }.build()
        return try {
            val response = Client.findProperties(
                DavResource(metadataClient, resource.location), GetContentLength.NAME, GetETag.NAME
            )
            val size = response[GetContentLength::class.java]?.contentLength
                ?.takeIf { it >= 0 } ?: throw IOException("Missing WebDAV file size")
            rememberVersion(size, response[GetETag::class.java]?.rawETag)
            size
        } finally {
            metadataCall.set(null)
        }
    }

    private fun rememberVersion(total: Long, rawTag: String?) {
        val tag = StrongEntityTag.parse(rawTag)
        if (fileSize?.let { it != total } == true ||
            (entityTag != null && rawTag != null && entityTag != tag)) {
            throw IOException("WebDAV file changed while it was open")
        }
        fileSize = total
        if (entityTag == null) entityTag = tag
    }

    private fun trackCall(reference: AtomicReference<Call?>, call: Call) {
        reference.set(call)
        if (!isOpen) {
            call.cancel()
            throw ClosedChannelException()
        }
    }

    private fun closeRange() {
        val current = range
        range = null
        try {
            current?.response?.close()
        } finally {
            rangeCall.set(null)
        }
    }

    private fun ensureOpen() {
        if (!isOpen) throw ClosedChannelException()
    }

    private inline fun <T> withChannelLock(action: () -> T): T = try {
        lock.withLock {
            ensureOpen()
            action()
        }
    } finally {
        if (!isOpen) releaseClosedResources()
    }

    private inline fun <T> interruptibleIo(completedWhen: (T) -> Boolean, action: () -> T): T {
        var completed = false
        try {
            begin()
            ensureOpen()
            return action().also { completed = completedWhen(it) }
        } finally {
            end(completed)
        }
    }

    override fun implCloseChannel() {
        rangeCall.get()?.cancel()
        metadataCall.get()?.cancel()
        releaseClosedResources()
    }

    private fun releaseClosedResources() {
        // An interrupt invokes implCloseChannel on the interrupting thread. The thread
        // doing I/O releases the response after leaving its critical section.
        if (!lock.tryLock()) return
        try {
            closeRange()
            cache = null
        } finally {
            lock.unlock()
        }
    }

    private class Range(val response: Response, val body: InputStream, val endExclusive: Long)

    private companion object {
        const val CACHE_SIZE = 256 * 1024
        const val HTTP_RANGE_NOT_SATISFIABLE = 416
        val CONTENT_RANGE = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+|\\*)", RegexOption.IGNORE_CASE)
        val UNSATISFIED_RANGE = Regex("bytes \\*/([0-9]+)", RegexOption.IGNORE_CASE)
    }
}
