/*
 * Copyright (c) 2026 Material Files contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.storage

import android.os.SystemClock
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import me.zhanghai.android.files.BuildConfig
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONException
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class NextcloudLoginFlowClient(
    private val client: OkHttpClient = newHttpClient(),
    private val nowMillis: () -> Long = SystemClock::elapsedRealtime,
    private val wait: suspend (Long) -> Unit = { delay(it) },
    private val pollIntervalMillis: Long = POLL_INTERVAL_MILLIS,
    private val timeoutMillis: Long = TOKEN_LIFETIME_MILLIS,
    private val wallClockMillis: () -> Long = System::currentTimeMillis
) {
    internal class Credentials(val serverUrl: HttpUrl, val loginName: String, val appPassword: String) {
        override fun toString(): String = "Credentials(<redacted>)"
    }

    internal class SignInSession(
        val baseUrl: String,
        val loginUrl: String,
        val pollEndpoint: String,
        val pollToken: String,
        val expiresAtMillis: Long
    ) {
        override fun toString(): String = "SignInSession(<redacted>)"
    }

    suspend fun signIn(serverInput: String, onLoginUrl: (String) -> Unit): Credentials {
        val session = startSignIn(serverInput)
        onLoginUrl(session.loginUrl)
        return pollSignIn(session)
    }

    suspend fun startSignIn(serverInput: String): SignInSession {
        val baseUrl = parseServerUrl(serverInput)
        val startUrl = baseUrl.newBuilder().addPathSegments("index.php/login/v2").build()
        val response = execute(
            Request.Builder().url(startUrl).header("User-Agent", userAgent).post(EMPTY_BODY).build()
        )
        if (response.code !in 200..299) throw IOException("Could not start Nextcloud sign-in")
        val flow = parseStartResponse(response.body, baseUrl)
        return SignInSession(
            baseUrl.toString(), flow.loginUrl.toString(), flow.pollEndpoint.toString(),
            flow.pollToken, wallClockMillis() + timeoutMillis
        )
    }

    suspend fun pollSignIn(
        session: SignInSession,
        beforeCredentialsDelivery: (Credentials) -> Boolean = { true }
    ): Credentials {
        val validated = validateSession(session)
        val remainingMillis = (session.expiresAtMillis - wallClockMillis()).coerceAtLeast(0L)
        if (remainingMillis == 0L) throw IOException("Nextcloud sign-in timed out")
        val deadline = nowMillis() + remainingMillis
        while (nowMillis() < deadline && wallClockMillis() < session.expiresAtMillis) {
            var deliveredCredentials: Credentials? = null
            val pollResponse = execute(
                Request.Builder()
                    .url(validated.pollEndpoint)
                    .header("User-Agent", userAgent)
                    .post(FormBody.Builder().add("token", session.pollToken).build())
                    .build()
            ) { response ->
                if (response.code != 200) {
                    true
                } else {
                    val received = parseCredentials(response.body, validated.baseUrl)
                    if (!beforeCredentialsDelivery(received)) {
                        false
                    } else {
                        deliveredCredentials = received
                        true
                    }
                }
            }
            when (pollResponse.code) {
                200 -> return checkNotNull(deliveredCredentials)
                404 -> wait(minOf(
                    pollIntervalMillis,
                    (deadline - nowMillis()).coerceAtLeast(1L),
                    (session.expiresAtMillis - wallClockMillis()).coerceAtLeast(1L)
                ))
                else -> throw IOException("Nextcloud sign-in failed")
            }
        }
        throw IOException("Nextcloud sign-in timed out")
    }

    private fun validateSession(session: SignInSession): ValidatedSession {
        try {
            val baseUrl = parseServerUrl(session.baseUrl)
            val loginUrl = parseSameOriginUrl(session.loginUrl, baseUrl)
            val pollEndpoint = parseSameOriginUrl(session.pollEndpoint, baseUrl)
            if (session.pollToken.isEmpty() || session.pollToken.length > MAX_POLL_TOKEN_LENGTH ||
                session.pollToken.any(Char::isISOControl) || session.expiresAtMillis <= wallClockMillis()
            ) {
                throw IOException("Invalid Nextcloud sign-in session")
            }
            return ValidatedSession(baseUrl, loginUrl, pollEndpoint)
        } catch (_: IllegalArgumentException) {
            throw IOException("Invalid Nextcloud sign-in session")
        }
    }

    private class ValidatedSession(
        val baseUrl: HttpUrl,
        @Suppress("unused") val loginUrl: HttpUrl,
        val pollEndpoint: HttpUrl
    )

    suspend fun fetchUserId(credentials: Credentials): String {
        if (!credentials.loginName.isNotEmpty() || credentials.loginName.contains(':') ||
            credentials.loginName.any(Char::isISOControl)
        ) {
            throw IOException("Nextcloud returned an invalid login name")
        }
        val userUrl = credentials.serverUrl.newBuilder()
            .addPathSegments("ocs/v2.php/cloud/user")
            .addQueryParameter("format", "json")
            .build()
        val request = Request.Builder()
            .url(userUrl)
            .header("User-Agent", userAgent)
            .header("OCS-APIREQUEST", "true")
            .header(
                "Authorization",
                okhttp3.Credentials.basic(credentials.loginName, credentials.appPassword, Charsets.UTF_8)
            )
            .get()
            .build()
        val response = execute(request)
        if (response.code !in 200..299) throw IOException("Could not read the Nextcloud account")
        try {
            val ocs = JSONObject(response.body).getJSONObject("ocs")
            val meta = ocs.getJSONObject("meta")
            if (!meta.getString("status").equals("ok", ignoreCase = true)) {
                throw IOException("Could not read the Nextcloud account")
            }
            val userId = ocs.getJSONObject("data").getString("id")
            validateUserId(userId)
            return userId
        } catch (_: JSONException) {
            throw IOException("Could not read the Nextcloud account")
        }
    }

    private suspend fun execute(
        request: Request,
        beforeResume: ((HttpResponseData) -> Boolean)? = null
    ): HttpResponseData =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: java.io.IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(IOException("Could not connect to Nextcloud"))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use {
                            val source = it.body?.source()
                            if (source != null) source.request(MAX_RESPONSE_BYTES + 1L)
                            if ((source?.buffer?.size ?: 0L) > MAX_RESPONSE_BYTES) {
                                throw IOException("Nextcloud response was too large")
                            }
                            val body = source?.let { it.readByteArray(it.buffer.size) } ?: ByteArray(0)
                            val responseData = HttpResponseData(it.code, body.toString(Charsets.UTF_8))
                            if (beforeResume?.invoke(responseData) == false) {
                                if (continuation.isActive) continuation.cancel()
                                return@use
                            }
                            if (continuation.isActive) {
                                continuation.resume(
                                    responseData
                                )
                            }
                        }
                    } catch (_: Exception) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(IOException("Invalid Nextcloud response"))
                        }
                    }
                }
            })
        }

    private class HttpResponseData(val code: Int, val body: String) {
        override fun toString(): String = "HttpResponseData(code=$code, body=<redacted>)"
    }

    private class LoginFlow(val loginUrl: HttpUrl, val pollEndpoint: HttpUrl, val pollToken: String) {
        override fun toString(): String = "LoginFlow(<redacted>)"
    }

    private fun parseStartResponse(body: String, baseUrl: HttpUrl): LoginFlow = try {
        val json = JSONObject(body)
        val loginUrl = parseSameOriginUrl(json.getString("login"), baseUrl)
        val poll = json.getJSONObject("poll")
        val pollEndpoint = parseSameOriginUrl(poll.getString("endpoint"), baseUrl)
        val token = poll.getString("token")
        if (token.isEmpty() || token.length > MAX_POLL_TOKEN_LENGTH || token.any(Char::isISOControl)) {
            throw IOException("Invalid Nextcloud response")
        }
        LoginFlow(loginUrl, pollEndpoint, token)
    } catch (_: JSONException) {
        throw IOException("Invalid Nextcloud response")
    }

    private fun parseCredentials(body: String, baseUrl: HttpUrl): Credentials = try {
        val json = JSONObject(body)
        val serverUrl = parseSameOriginUrl(json.getString("server"), baseUrl)
        val loginName = json.getString("loginName")
        val appPassword = json.getString("appPassword")
        if (loginName.isEmpty() || appPassword.isEmpty() || loginName.any(Char::isISOControl)) {
            throw IOException("Invalid Nextcloud credentials")
        }
        Credentials(serverUrl, loginName, appPassword)
    } catch (_: JSONException) {
        throw IOException("Invalid Nextcloud credentials")
    }

    private fun parseSameOriginUrl(value: String, baseUrl: HttpUrl): HttpUrl {
        val url = value.toHttpUrlOrNull() ?: throw IOException("Invalid Nextcloud response")
        if (url.scheme != "https" || !url.hasSameOrigin(baseUrl) || url.username.isNotEmpty() ||
            url.password.isNotEmpty() || hasUserInfo(value) || url.query != null || url.fragment != null ||
            url.pathSegments.any { it.contains('/') || it.contains('\\') }
        ) {
            throw IOException("Nextcloud returned an unsafe URL")
        }
        return url
    }

    private val userAgent: String
        get() = "Material Files/${BuildConfig.VERSION_NAME}"

    companion object {
        private const val MAX_RESPONSE_BYTES = 1024 * 1024
        private const val POLL_INTERVAL_MILLIS = 1000L
        internal const val TOKEN_LIFETIME_MILLIS = 20 * 60 * 1000L
        private const val MAX_POLL_TOKEN_LENGTH = 4096
        private val EMPTY_BODY = FormBody.Builder().build()

        fun parseServerUrl(input: String): HttpUrl {
            val trimmed = input.trim()
            if (trimmed.isEmpty() || trimmed.any(Char::isISOControl)) {
                throw IllegalArgumentException("Enter a valid HTTPS server URL")
            }
            val candidate = if (SCHEME_PREFIX.containsMatchIn(trimmed)) trimmed else "https://$trimmed"
            val url = candidate.toHttpUrlOrNull()
                ?: throw IllegalArgumentException("Enter a valid HTTPS server URL")
            if (url.scheme != "https" || url.username.isNotEmpty() || url.password.isNotEmpty() || hasUserInfo(candidate) ||
                url.query != null || url.fragment != null
            ) {
                throw IllegalArgumentException("Enter an HTTPS server URL without sign-in details")
            }
            if (url.pathSegments.any { it.contains('/') || it.contains('\\') }) {
                throw IllegalArgumentException("Invalid Nextcloud server path")
            }
            val normalizedPath = url.encodedPath.trimEnd('/').ifEmpty { "/" }
            return url.newBuilder().encodedPath(normalizedPath).build()
        }

        fun canonicalizeServerUrl(input: String): String = parseServerUrl(input).toString().trimEnd('/')

        fun createDavRelativePath(serverUrl: String, userId: String): String {
            validateUserId(userId)
            val pathSegments = parseServerUrl(serverUrl).pathSegments.dropLastWhile { it.isEmpty() }
            return (pathSegments + listOf("remote.php", "dav", "files", userId)).joinToString("/")
        }

        private fun validateUserId(userId: String) {
            if (userId.isEmpty() || userId == "." || userId == ".." || userId.contains('/') ||
                userId.contains('\\') || userId.any(Char::isISOControl)
            ) {
                throw IOException("Nextcloud returned an invalid account identifier")
            }
        }

        private fun HttpUrl.hasSameOrigin(other: HttpUrl): Boolean =
            scheme == other.scheme && host.equals(other.host, ignoreCase = true) && port == other.port

        private fun hasUserInfo(value: String): Boolean {
            val authorityStart = value.indexOf("://") + 3
            if (authorityStart < 3) return false
            return value.substring(authorityStart).takeWhile { it != '/' && it != '?' && it != '#' }
                .contains('@')
        }

        private val SCHEME_PREFIX = Regex("^[A-Za-z][A-Za-z0-9+.-]*://")

        private fun newHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
