package me.zhanghai.android.files.provider.webdav.client

import java.io.IOException
import okhttp3.HttpUrl

/** A DAV client may send credentials and file data only to its configured TLS origin. */
internal object WebDavEndpointPolicy {
    private fun isUnauthenticatedLoopback(authority: Authority, authentication: Authentication?): Boolean =
        authority.protocol == Protocol.DAV && authentication is NoneAuthentication &&
            authority.host in setOf("127.0.0.1", "[::1]", "::1")

    fun requireSecure(authority: Authority, authentication: Authentication?) {
        if (authority.protocol != Protocol.DAVS &&
            !isUnauthenticatedLoopback(authority, authentication)) {
            throw IOException("WebDAV connections require HTTPS")
        }
    }

    fun isAllowed(authority: Authority, url: HttpUrl, authentication: Authentication?): Boolean {
        if (authority.protocol != Protocol.DAVS &&
            !isUnauthenticatedLoopback(authority, authentication)) return false
        if (url.scheme != authority.protocol.httpScheme) return false
        val expected = try {
            HttpUrl.Builder().scheme(authority.protocol.httpScheme)
                .host(authority.host).port(authority.port).build()
        } catch (_: IllegalArgumentException) {
            return false
        }
        return url.host == expected.host && url.port == expected.port
    }

    fun requireAllowed(authority: Authority, url: HttpUrl, authentication: Authentication?) {
        if (!isAllowed(authority, url, authentication)) {
            throw IOException("WebDAV request was redirected outside its configured origin")
        }
    }
}
