/*
 * Copyright (c) 2026 Material Files contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.storage

import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Credentials

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NextcloudLoginFlowClientTest {
    @Test
    fun signInPostsTokenAndAcceptsOnly404UntilCredentialsArrive() = runBlocking {
        val requests = mutableListOf<Request>()
        val interceptor = QueuedInterceptor(requests, listOf(
            200 to startResponse(),
            404 to "pending",
            200 to credentialsResponse()
        ))
        val client = newLoginClient(interceptor, wait = {})
        var browserUrl: String? = null

        val credentials = client.signIn("cloud.example/nextcloud") { browserUrl = it }

        assertEquals("https://cloud.example/nextcloud/flow/key", browserUrl)
        assertEquals("login@example.com", credentials.loginName)
        assertEquals("app-secret", credentials.appPassword)
        assertEquals(3, requests.size)
        assertEquals("POST", requests[0].method)
        assertEquals("/nextcloud/index.php/login/v2", requests[0].url.encodedPath)
        assertEquals("POST", requests[1].method)
        assertEquals("/nextcloud/login/v2/poll", requests[1].url.encodedPath)
        assertEquals("token=poll-token", requestBody(requests[1]))
    }

    @Test
    fun oversizedResponseIsRejectedWithoutReadingAnUnboundedBody() = runBlocking {
        val hugeJson = "{" + "x".repeat(1024 * 1024)
        val interceptor = QueuedInterceptor(mutableListOf(), listOf(200 to hugeJson))
        val client = newLoginClient(interceptor, wait = {})

        val exception = assertThrows(IOException::class.java) {
            runBlocking { client.signIn("cloud.example") {} }
        }

        assertFalse(exception.message.orEmpty().contains("poll-token"))
    }

    @Test
    fun rejectsHostileOrCrossOriginUrlsBeforeSendingPollToken() = runBlocking {
        for (url in listOf(
            "http://cloud.example", "https://user:pass@cloud.example", "https://cloud.example/?x=1",
            "https://cloud.example/#fragment", "https://cloud.example/encoded%2Fslash"
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                NextcloudLoginFlowClient.parseServerUrl(url)
            }
        }
        assertEquals(
            "https://cloud.example:8443/nextcloud",
            NextcloudLoginFlowClient.canonicalizeServerUrl("cloud.example:8443/nextcloud/")
        )

        val requests = mutableListOf<Request>()
        val interceptor = QueuedInterceptor(requests, listOf(
            200 to startResponse(loginUrl = "https://evil.example/flow", pollUrl = "https://cloud.example/poll")
        ))
        val client = newLoginClient(interceptor, wait = {})

        assertThrows(IOException::class.java) { runBlocking { client.signIn("cloud.example") {} } }
        assertEquals(1, requests.size)
        assertEquals("https://cloud.example/index.php/login/v2", requests.single().url.toString())
    }

    @Test
    fun accountLookupUsesOcsHeaderAndReturnsUidDifferentFromLoginName() = runBlocking {
        val requests = mutableListOf<Request>()
        val interceptor = QueuedInterceptor(requests, listOf(
            200 to startResponse(),
            200 to credentialsResponse(),
            200 to """{"ocs":{"meta":{"status":"ok","statuscode":100},"data":{"id":"actual_uid"}}}"""
        ))
        val client = newLoginClient(interceptor, wait = {})

        val credentials = client.signIn("cloud.example/nextcloud") {}
        val userId = client.fetchUserId(credentials)

        assertEquals("actual_uid", userId)
        assertEquals("/nextcloud/ocs/v2.php/cloud/user", requests[2].url.encodedPath)
        assertEquals("json", requests[2].url.queryParameter("format"))
        assertEquals("true", requests[2].header("OCS-APIREQUEST"))
        assertTrue(requests[2].header("User-Agent").orEmpty().startsWith("Material Files/"))
        assertEquals(Credentials.basic("login@example.com", "app-secret", Charsets.UTF_8), requests[2].header("Authorization"))
    }

    @Test
    fun failedOcsLookupCanRetryWithSameCredentialsWithoutPollingAgain() = runBlocking {
        val requests = mutableListOf<Request>()
        val interceptor = QueuedInterceptor(requests, listOf(
            200 to startResponse(),
            200 to credentialsResponse(),
            503 to "temporarily unavailable",
            200 to """{"ocs":{"meta":{"status":"ok","statuscode":200},"data":{"id":"uid"}}}"""
        ))
        val client = newLoginClient(interceptor, wait = {})
        val credentials = client.signIn("cloud.example") {}

        assertThrows(IOException::class.java) { runBlocking { client.fetchUserId(credentials) } }
        assertEquals("app-secret", credentials.appPassword)
        assertEquals("uid", client.fetchUserId(credentials))
        assertEquals(4, requests.size)
        assertEquals(1, requests.count { it.url.encodedPath.endsWith("/login/v2/poll") })
    }

    @Test
    fun resumedSessionValidatesOriginAndExpiryBeforeSendingPollToken() = runBlocking {
        val requests = mutableListOf<Request>()
        val interceptor = QueuedInterceptor(requests, listOf(200 to credentialsResponse()))
        val now = System.currentTimeMillis()
        val client = NextcloudLoginFlowClient(
            newHttpClient(interceptor), wait = {}, wallClockMillis = { now }
        )

        for (session in listOf(
            NextcloudLoginFlowClient.SignInSession(
                "https://cloud.example", "https://cloud.example/flow",
                "https://evil.example/poll", "poll-token", now + 60_000
            ),
            NextcloudLoginFlowClient.SignInSession(
                "https://cloud.example", "https://cloud.example/flow",
                "https://cloud.example/poll", "poll-token", now - 1
            )
        )) {
            assertThrows(IOException::class.java) { runBlocking { client.pollSignIn(session) } }
        }
        assertTrue(requests.isEmpty())
    }

    @Test
    fun poll200CredentialsSinkRunsEvenWhenCallerIsCancelledBeforeContinuationDispatch() = runBlocking {
        val responseSeen = CountDownLatch(1)
        val releaseSink = CountDownLatch(1)
        val persisted = AtomicReference<NextcloudLoginFlowClient.Credentials?>()
        val interceptor = QueuedInterceptor(mutableListOf(), listOf(200 to credentialsResponse()))
        val client = newLoginClient(interceptor, wait = {})
        val now = System.currentTimeMillis()
        val session = NextcloudLoginFlowClient.SignInSession(
            "https://cloud.example", "https://cloud.example/flow",
            "https://cloud.example/poll", "poll-token", now + 60_000
        )

        val operation = async(Dispatchers.IO) {
            client.pollSignIn(session) { credentials ->
                responseSeen.countDown()
                releaseSink.await(3, TimeUnit.SECONDS)
                persisted.set(credentials)
                true
            }
        }
        assertTrue(withContext(Dispatchers.IO) { responseSeen.await(3, TimeUnit.SECONDS) })
        operation.cancel()
        releaseSink.countDown()
        operation.cancelAndJoin()

        assertEquals("app-secret", persisted.get()?.appPassword)
    }

    @Test
    fun timeoutAndCancellationStopPolling() = runBlocking {
        var now = 0L
        val timeoutInterceptor = QueuedInterceptor(mutableListOf(), listOf(
            200 to startResponse(), 404 to "pending", 404 to "pending"
        ))
        val timeoutClient = NextcloudLoginFlowClient(
            newHttpClient(timeoutInterceptor), nowMillis = { now },
            wait = { now += it }, pollIntervalMillis = 1, timeoutMillis = 2
        )
        assertThrows(IOException::class.java) { runBlocking { timeoutClient.signIn("cloud.example") {} } }

        val pollEntered = CountDownLatch(1)
        val callCancelled = CountDownLatch(1)
        val count = AtomicInteger()
        val blockingInterceptor = Interceptor { chain ->
            if (count.getAndIncrement() == 0) {
                response(chain.request(), 200, startResponse())
            } else {
                pollEntered.countDown()
                while (!chain.call().isCanceled()) Thread.sleep(5)
                callCancelled.countDown()
                throw IOException("cancelled")
            }
        }
        val cancellationClient = NextcloudLoginFlowClient(
            newHttpClient(blockingInterceptor), wait = {}
        )
        val operation = async { cancellationClient.signIn("cloud.example") {} }
        assertTrue(withContext(Dispatchers.IO) { pollEntered.await(3, TimeUnit.SECONDS) })
        operation.cancelAndJoin()
        assertTrue(withContext(Dispatchers.IO) { callCancelled.await(3, TimeUnit.SECONDS) })
    }

    @Test
    fun davRelativePathDecodesUrlSegmentsOnceAndRejectsUidPathTraversal() {
        val relativePath = NextcloudLoginFlowClient.createDavRelativePath(
            "https://cloud.example/next%20cloud/%40%2B/%25", "uid@+%"
        )

        assertEquals("next cloud/@+/%/remote.php/dav/files/uid@+%", relativePath)
        val server = NextcloudServer(
            1L, null, "https://cloud.example/next%20cloud/%40%2B/%25", "login@example.com",
            "uid@+%", "ciphertext", "iv"
        )
        val path = server.path
        try {
            assertEquals("/next cloud/@+/%/remote.php/dav/files/uid@+%", path.toString())
            assertEquals(
                "/next%20cloud/@+/%25/remote.php/dav/files/uid@+%25",
                path.toUri().rawPath
            )
        } finally {
            path.fileSystem.close()
        }
        assertThrows(IOException::class.java) {
            NextcloudLoginFlowClient.createDavRelativePath("https://cloud.example", "../other")
        }
        assertThrows(IOException::class.java) {
            NextcloudLoginFlowClient.createDavRelativePath("https://cloud.example", "a/b")
        }
    }

    private fun newLoginClient(
        interceptor: Interceptor,
        wait: suspend (Long) -> Unit
    ) = NextcloudLoginFlowClient(newHttpClient(interceptor), wait = wait, pollIntervalMillis = 0)

    private fun newHttpClient(interceptor: Interceptor) =
        OkHttpClient.Builder().addInterceptor(interceptor).build()

    private fun requestBody(request: Request): String = Buffer().apply {
        request.body!!.writeTo(this)
    }.readUtf8()

    private fun startResponse(
        loginUrl: String = "https://cloud.example/nextcloud/flow/key",
        pollUrl: String = "https://cloud.example/nextcloud/login/v2/poll"
    ) = """{"login":"$loginUrl","poll":{"token":"poll-token","endpoint":"$pollUrl"}}"""

    private fun credentialsResponse() =
        """{"server":"https://cloud.example/nextcloud","loginName":"login@example.com","appPassword":"app-secret"}"""

    private class QueuedInterceptor(
        private val requests: MutableList<Request>,
        responses: List<Pair<Int, String>>
    ) : Interceptor {
        private val responses = ArrayDeque(responses)

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            requests += request
            val (code, body) = responses.removeFirst()
            return response(request, code, body)
        }
    }

    companion object {
        private fun response(request: Request, code: Int, body: String) =
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("test")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
    }
}
