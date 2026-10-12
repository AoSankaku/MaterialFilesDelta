/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.webdav

import at.bitfire.dav4jvm.Response
import at.bitfire.dav4jvm.property.webdav.GetContentLength
import at.bitfire.dav4jvm.property.webdav.ResourceType
import java.io.IOException
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.provider.webdav.client.Client

/** A fresh Depth:1 collection listing. It deliberately bypasses Client's one-shot UI cache. */
internal data class WebDavDirectorySnapshot(
    val attributes: BasicFileAttributes,
    val members: Map<String, WebDavDirectoryMember>
) {
    companion object {
        fun read(directory: WebDavPath): WebDavDirectorySnapshot {
            val properties = try {
                Client.findFreshDirectoryProperties(directory)
            } catch (exception: at.bitfire.dav4jvm.exception.DavException) {
                throw exception.toFileSystemException(directory.toString())
            }
            requireMatchingHref(properties.self, directory, allowTrailingSlash = true)
            val selfAttributes = readAttributes(properties.self, directory)
            if (!selfAttributes.isDirectory) throw IOException("WebDAV snapshot root is not a directory")

            val members = LinkedHashMap<String, WebDavDirectoryMember>()
            for (response in properties.members) {
                val name = response.hrefName()
                if (name.isEmpty() || name == "." || name == ".." ||
                    '/' in name || '\\' in name || name.any(Char::isISOControl)
                ) {
                    throw IOException("Invalid WebDAV member name")
                }
                val path = directory.resolve(name)
                val isDirectory = response[ResourceType::class.java]
                    ?.types?.contains(ResourceType.COLLECTION) == true
                requireMatchingHref(response, path, allowTrailingSlash = isDirectory)
                if (members.containsKey(name)) throw IOException("Duplicate WebDAV member name")
                val attributes = readAttributes(response, path)
                members[name] = WebDavDirectoryMember(name, path, attributes)
            }
            return WebDavDirectorySnapshot(selfAttributes, members)
        }

        fun readFreshFileAttributes(path: WebDavPath): BasicFileAttributes {
            val response = try {
                Client.findFreshProperties(path)
            } catch (exception: at.bitfire.dav4jvm.exception.DavException) {
                throw exception.toFileSystemException(path.toString())
            }
            requireMatchingHref(response, path, allowTrailingSlash = false)
            return readAttributes(response, path)
        }

        private fun readAttributes(response: Response, path: WebDavPath): BasicFileAttributes {
            val resourceType = response[ResourceType::class.java]
                ?: throw IOException("Missing WebDAV resource type")
            val isDirectory = ResourceType.COLLECTION in resourceType.types
            if (!isDirectory && resourceType.types.isNotEmpty()) {
                throw IOException("Unsupported WebDAV resource type")
            }
            if (!isDirectory && response[GetContentLength::class.java]?.contentLength == null) {
                throw IOException("Missing WebDAV content-length property")
            }
            val attributes = WebDavFileAttributes.from(response, path)
            if (attributes.isDirectory != isDirectory || attributes.size() < 0) {
                throw IOException("Invalid WebDAV member attributes")
            }
            return attributes
        }

        private fun requireMatchingHref(
            response: Response,
            expected: WebDavPath,
            allowTrailingSlash: Boolean
        ) {
            val actual = response.href
            val expectedUrl = expected.url
            if (actual.scheme != expectedUrl.scheme || actual.host != expectedUrl.host ||
                actual.port != expectedUrl.port || actual.query != null || actual.fragment != null ||
                normalizePathSegments(actual.pathSegments, allowTrailingSlash) !=
                    normalizePathSegments(expectedUrl.pathSegments, allowTrailingSlash)
            ) {
                throw IOException("WebDAV response href does not match requested resource")
            }
        }

        private fun normalizePathSegments(segments: List<String>, allowTrailingSlash: Boolean): List<String> =
            if (allowTrailingSlash && segments.size > 1 && segments.last().isEmpty()) {
                segments.dropLast(1)
            } else segments
    }
}

internal data class WebDavDirectoryMember(
    val name: String,
    val path: WebDavPath,
    val attributes: BasicFileAttributes
)
