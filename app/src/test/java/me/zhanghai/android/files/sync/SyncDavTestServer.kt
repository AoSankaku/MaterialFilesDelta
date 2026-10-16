/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.net.Uri
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.StandardCopyOption
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.security.MessageDigest
import java.text.Normalizer
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.Executors
import java8.nio.file.Files as ProviderFiles
import java8.nio.file.Path
import me.zhanghai.android.files.provider.common.moveTo
import me.zhanghai.android.files.provider.webdav.WebDavFileSystemProvider
import me.zhanghai.android.files.provider.webdav.client.Authenticator
import me.zhanghai.android.files.provider.webdav.client.Authority
import me.zhanghai.android.files.provider.webdav.client.Client
import me.zhanghai.android.files.provider.webdav.client.NoneAuthentication
import me.zhanghai.android.files.provider.webdav.client.Protocol
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.WebDavServer
import me.zhanghai.android.files.storage.WebDavServerAuthenticator
import me.zhanghai.android.files.util.valueCompat

/** A small in-process DAV server backed by temporary local folders. */
internal class SyncDavTestServer(
    val emitEntityTags: Boolean = false,
    val computeUploadSha256: Boolean = false,
    val nextcloudLayout: Boolean = false,
    val normalizeNfcLookup: Boolean = false
) : AutoCloseable {
    private val parent = Files.createTempDirectory("material-files-sync-dav-test").toFile()
    val left: File = File(parent, "left").apply { mkdir() }
    val right: File = File(parent, "right").apply { mkdir() }
    private val httpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val executor = Executors.newCachedThreadPool()
    private val previousStorages = Settings.STORAGES.valueCompat
    private val previousAuthenticator = runCatching { Client.authenticator }.getOrNull()
    val authority = Authority(
        Protocol.DAV, "127.0.0.1", httpServer.address.port, "sync-test-${UUID.randomUUID()}"
    )
    private val fileSystem = WebDavFileSystemProvider.getOrNewFileSystem(authority)
    val davRoot = if (nextcloudLayout) "/remote.php/dav/files/fixture" else ""
    val leftPath: Path = fileSystem.getPath("$davRoot/left")
    val rightPath: Path = fileSystem.getPath("$davRoot/right")
    val forbiddenPaths = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    val requests = java.util.Collections.synchronizedList(mutableListOf<Request>())
    @Volatile var onRequest: ((Request) -> Unit)? = null
    @Volatile var transformPropfindResponse: ((Request, ByteArray) -> ByteArray)? = null
    @Volatile var transformPutHeaders: ((Request, Map<String, List<String>>) -> Map<String, List<String>>)? = null
    @Volatile var entityTagOverride: ((String, File) -> String?)? = null
    @Volatile var truncateGetResponse: ((Request) -> Boolean)? = null
    val downloadedBytes = AtomicLong()

    data class Request(val method: String, val path: String, val depth: String?, val requestedHash: String? = null)

    init {
        httpServer.executor = executor
        httpServer.createContext("/") { exchange -> handle(exchange) }
        httpServer.start()
        Settings.STORAGES.putValue(
            previousStorages + if (nextcloudLayout) listOf(
                WebDavServer(null, null, authority, NoneAuthentication, davRoot.trimStart('/'))
            ) else listOf(
                WebDavServer(null, null, authority, NoneAuthentication, "left"),
                WebDavServer(null, null, authority, NoneAuthentication, "right")
            )
        )
        Client.authenticator = object : Authenticator {
            override fun getAuthentication(authority: Authority) = NoneAuthentication
        }
    }

    fun path(path: String): Path = fileSystem.getPath(path)

    /** Refresh the WebDAV client's cached file properties after changing its backing file. */
    fun refresh(path: Path) {
        val temporary = path.resolveSibling(".fixture-refresh-${UUID.randomUUID()}")
        path.moveTo(temporary)
        temporary.moveTo(path)
    }

    /** Delete through the provider so its cached properties are invalidated as well. */
    fun delete(path: Path) {
        ProviderFiles.delete(path)
    }

    override fun close() {
        Settings.STORAGES.putValue(previousStorages)
        Client.authenticator = previousAuthenticator ?: WebDavServerAuthenticator
        fileSystem.close()
        httpServer.stop(0)
        executor.shutdownNow()
        parent.deleteRecursively()
    }

    private fun handle(exchange: HttpExchange) {
        try {
            val requestPath = exchange.requestURI.path
            val request = Request(exchange.requestMethod, requestPath, exchange.requestHeaders.getFirst("Depth"),
                exchange.requestHeaders.getFirst("X-Hash"))
            requests += request
            onRequest?.invoke(request)
            if (forbiddenPaths.any { requestPath == it || requestPath.startsWith("$it/") }) {
                respond(exchange, 403)
                return
            }
            val file = backingFile(requestPath)
            if (file == null) {
                respond(exchange, 404)
                return
            }
            when (exchange.requestMethod.uppercase()) {
                "PROPFIND" -> propfind(exchange, requestPath, file)
                "GET" -> if (file.isFile) {
                    val bytes = file.readBytes()
                    downloadedBytes.addAndGet(bytes.size.toLong())
                    if (truncateGetResponse?.invoke(request) == true) {
                        exchange.responseHeaders.set("Connection", "close")
                        exchange.sendResponseHeaders(200, bytes.size.toLong())
                        exchange.responseBody.write(bytes, 0, bytes.size / 2)
                        exchange.responseBody.flush()
                    } else respond(exchange, 200, bytes)
                } else respond(exchange, 404)
                "PUT" -> {
                    file.parentFile?.mkdirs()
                    exchange.requestBody.use { input ->
                        file.outputStream().use { output -> input.copyTo(output) }
                    }
                    val headers = buildMap<String, List<String>> {
                        if (emitEntityTags) entityTag(requestPath, file)?.let { put("ETag", listOf(it)) }
                        if (computeUploadSha256 && request.requestedHash == "sha256") {
                            put("X-Hash-SHA256", listOf(sha256(file.readBytes())))
                        }
                    }
                    (transformPutHeaders?.invoke(request, headers) ?: headers).forEach { (name, values) ->
                        exchange.responseHeaders[name] = values
                    }
                    respond(exchange, 201)
                }
                "MKCOL" -> respond(exchange, if (file.mkdir()) 201 else 405)
                "MOVE" -> move(exchange, file)
                "DELETE" -> delete(exchange, file)
                "PROPPATCH" -> respond(exchange, 207, EMPTY_MULTI_STATUS)
                "OPTIONS" -> respond(exchange, 200)
                else -> respond(exchange, 405)
            }
        } catch (_: Exception) {
            runCatching { respond(exchange, 500) }
        } finally {
            exchange.close()
        }
    }

    private fun propfind(exchange: HttpExchange, requestPath: String, file: File) {
        if (!file.exists()) {
            respond(exchange, 404)
            return
        }
        val paths = buildList {
            add(requestPath)
            if (file.isDirectory && exchange.requestHeaders.getFirst("Depth") == "1") {
                file.listFiles()?.sortedBy(File::getName)?.forEach { add("${requestPath.trimEnd('/')}/${it.name}") }
            }
        }
        val body = buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
            append("<d:multistatus xmlns:d=\"DAV:\">")
            for (path in paths) {
                val item = backingFile(path) ?: continue
                val href = encodedPath(path) + if (item.isDirectory) "/" else ""
                val collection = if (item.isDirectory) "<d:collection/>" else ""
                append("<d:response><d:href>").append(xml(href)).append("</d:href>")
                append("<d:propstat><d:prop><d:resourcetype>").append(collection)
                append("</d:resourcetype><d:getcontentlength>").append(item.length())
                append("</d:getcontentlength><d:getlastmodified>")
                    .append(DateTimeFormatter.RFC_1123_DATE_TIME.format(
                        Instant.ofEpochMilli(item.lastModified()).atZone(ZoneOffset.UTC)
                    ))
                append("</d:getlastmodified><d:creationdate>2020-01-01T00:00:00Z</d:creationdate>")
                if (emitEntityTags) entityTag(path, item)?.let { tag ->
                    append("<d:getetag>").append(xml(tag)).append("</d:getetag>")
                }
                append("</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>")
            }
            append("</d:multistatus>")
        }.toByteArray(Charsets.UTF_8)
        val request = Request(exchange.requestMethod, requestPath, exchange.requestHeaders.getFirst("Depth"))
        respond(exchange, 207, transformPropfindResponse?.invoke(request, body) ?: body)
    }

    private fun move(exchange: HttpExchange, source: File) {
        val destination = exchange.requestHeaders.getFirst("Destination")?.let {
            runCatching { URI.create(it).path }.getOrNull()
        }?.let(::backingFile)
        if (destination == null || !source.exists()) {
            respond(exchange, 404)
            return
        }
        val overwrite = exchange.requestHeaders.getFirst("Overwrite")?.equals("F", ignoreCase = true) != true
        if ((destination.exists() && !overwrite) || destination.parentFile?.isDirectory != true) {
            respond(exchange, 412)
            return
        }
        try {
            if (overwrite) {
                Files.move(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } else {
                Files.move(source.toPath(), destination.toPath())
            }
            respond(exchange, 201)
        } catch (_: Exception) {
            respond(exchange, 409)
        }
    }

    private fun delete(exchange: HttpExchange, file: File) {
        if (!file.exists()) {
            respond(exchange, 404)
        } else if (file.isDirectory && file.list()?.isNotEmpty() == true) {
            respond(exchange, 409)
        } else if (file.delete()) {
            respond(exchange, 204)
        } else {
            respond(exchange, 409)
        }
    }

    private fun backingFile(requestPath: String): File? {
        val localPath = if (nextcloudLayout) {
            if (requestPath != davRoot && !requestPath.startsWith("$davRoot/")) return null
            requestPath.removePrefix(davRoot)
        } else requestPath
        val segments = localPath.split('/').filter(String::isNotEmpty)
        if (nextcloudLayout && segments.isEmpty()) return parent
        if (segments.isEmpty() || segments.any { it == "." || it == ".." || '\\' in it }) {
            return null
        }
        val root = when (segments.first()) {
            "left" -> left
            "right" -> right
            else -> return null
        }
        return segments.drop(1).fold(root) { current, segment ->
            val resolvedSegment = if (normalizeNfcLookup) {
                Normalizer.normalize(segment, Normalizer.Form.NFC)
            } else segment
            File(current, resolvedSegment)
        }
    }

    fun entityTag(path: String, file: File): String? {
        val override = entityTagOverride
        return if (override != null) override(path, file) else
            "\"v-${sha256(if (file.isFile) file.readBytes() else
                (file.lastModified().toString() + file.list()?.sorted()).toByteArray())}\""
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun encodedPath(path: String): String =
        path.split('/').joinToString("/") { Uri.encode(it, "-._~") }

    private fun xml(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    private fun respond(exchange: HttpExchange, status: Int, body: ByteArray = ByteArray(0)) {
        exchange.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
        if (body.isNotEmpty()) exchange.responseBody.use { it.write(body) }
    }

    companion object {
        private val EMPTY_MULTI_STATUS =
            "<d:multistatus xmlns:d=\"DAV:\"></d:multistatus>".toByteArray(Charsets.UTF_8)
    }
}
