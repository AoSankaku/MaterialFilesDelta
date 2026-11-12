package me.zhanghai.android.files.provider.webdav.client

import java.io.IOException
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WebDavEndpointPolicyTest {
    private val authority = Authority(Protocol.DAVS, "dav.example.co.uk", 8443, "alice")
    private val password = PasswordAuthentication("secret")

    @Test fun onlyConfiguredTlsOriginCanReceiveRequests() {
        assertTrue(WebDavEndpointPolicy.isAllowed(authority,
            "https://dav.example.co.uk:8443/path".toHttpUrl(), password))
        assertFalse(WebDavEndpointPolicy.isAllowed(authority,
            "https://evil.example.co.uk:8443/path".toHttpUrl(), password))
        assertFalse(WebDavEndpointPolicy.isAllowed(authority,
            "https://dav.example.co.uk/path".toHttpUrl(), password))
        assertFalse(WebDavEndpointPolicy.isAllowed(authority,
            "http://dav.example.co.uk:8443/path".toHttpUrl(), password))
    }

    @Test fun httpCannotCreateAClientEvenWithoutCredentials() {
        val http = authority.copy(protocol = Protocol.DAV)
        assertThrows(IOException::class.java) { WebDavEndpointPolicy.requireSecure(http, password) }
        assertFalse(WebDavEndpointPolicy.isAllowed(http,
            "http://dav.example.co.uk:8443/path".toHttpUrl(), password))
        val loopback = http.copy(host = "127.0.0.1")
        assertTrue(WebDavEndpointPolicy.isAllowed(loopback,
            "http://127.0.0.1:8443/path".toHttpUrl(), NoneAuthentication))
    }
}
