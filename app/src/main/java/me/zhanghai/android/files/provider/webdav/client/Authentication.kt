/*
 * Copyright (c) 2024 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.webdav.client

import android.os.Parcelable
import at.bitfire.dav4jvm.BasicDigestAuthHandler
import at.bitfire.dav4jvm.UrlUtils
import kotlinx.parcelize.Parcelize
import okhttp3.Authenticator
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route

sealed class Authentication : Parcelable {
    abstract fun createAuthenticatorInterceptor(authority: Authority): AuthenticatorInterceptor
}

interface AuthenticatorInterceptor : Authenticator, Interceptor

@Parcelize
data object NoneAuthentication : Authentication() {
    override fun createAuthenticatorInterceptor(authority: Authority): AuthenticatorInterceptor =
        object : AuthenticatorInterceptor {
            override fun authenticate(route: Route?, response: Response): Request? = null

            override fun intercept(chain: Interceptor.Chain): Response =
                chain.proceed(chain.request())
        }
}

@Parcelize
data class PasswordAuthentication(
    val password: String
) : Authentication() {
    override fun toString(): String = "PasswordAuthentication(password=<redacted>)"

    override fun createAuthenticatorInterceptor(authority: Authority): AuthenticatorInterceptor =
        object : AuthenticatorInterceptor {
            private val basicDigestAuthHandler = BasicDigestAuthHandler(
                UrlUtils.hostToDomain(authority.host), authority.username, password.toCharArray()
            )

            override fun authenticate(route: Route?, response: Response): Request? =
                if (WebDavEndpointPolicy.isAllowed(authority, response.request.url,
                        this@PasswordAuthentication)) {
                    basicDigestAuthHandler.authenticate(route, response)
                } else null

            override fun intercept(chain: Interceptor.Chain): Response {
                WebDavEndpointPolicy.requireAllowed(authority, chain.request().url,
                    this@PasswordAuthentication)
                return basicDigestAuthHandler.intercept(chain)
            }
        }
}

@Parcelize
data class AccessTokenAuthentication(
    val accessToken: String
) : Authentication() {
    override fun toString(): String = "AccessTokenAuthentication(accessToken=<redacted>)"

    override fun createAuthenticatorInterceptor(authority: Authority): AuthenticatorInterceptor =
        object : AuthenticatorInterceptor {
            override fun authenticate(route: Route?, response: Response): Request? = null

            override fun intercept(chain: Interceptor.Chain): Response {
                val request = chain.request()
                WebDavEndpointPolicy.requireAllowed(authority, request.url,
                    this@AccessTokenAuthentication)
                val newRequest = request.newBuilder()
                    .header("Authorization", "Bearer $accessToken")
                    .build()
                return chain.proceed(newRequest)
            }
        }

}
