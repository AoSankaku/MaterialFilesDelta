/*
 * Copyright (c) 2026 Material Files contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.storage

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CancellationException
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.Shadows.shadowOf
import android.os.Looper
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class EditNextcloudViewModelTest {
    @Test
    fun browserRequestIsRetainedUntilConsumedAndCanBeReopenedOnce() {
        val interceptor = FlowInterceptor(pollResponses = listOf(404 to "pending"))
        val loginClient = loginClient(interceptor, wait = { awaitCancellation() })
        val viewModel = EditNextcloudViewModel(loginClient) { credentials, name, id ->
            fakeServer(credentials, name, id)
        }
        viewModel.signIn("cloud.example", null, null)

        awaitState(viewModel) { it is NextcloudSignInState.WaitingForBrowser }
        val first = viewModel.takeBrowserRequest()
        assertEquals("https://cloud.example/flow/key", first)
        assertNull(viewModel.takeBrowserRequest())
        viewModel.reopenBrowser()
        assertEquals(first, viewModel.takeBrowserRequest())
        assertNull(viewModel.takeBrowserRequest())
        viewModel.cancelSignIn()
    }

    @Test
    fun duplicateSignInTapStartsOnlyOneFlowAndCancelStopsItsPoll() {
        val interceptor = FlowInterceptor(pollResponses = listOf(404 to "pending"))
        val loginClient = loginClient(interceptor, wait = { awaitCancellation() })
        val viewModel = EditNextcloudViewModel(loginClient) { credentials, name, id ->
            fakeServer(credentials, name, id)
        }

        viewModel.signIn("cloud.example", null, null)
        viewModel.signIn("cloud.example", null, null)
        awaitState(viewModel) {
            it is NextcloudSignInState.WaitingForBrowser &&
                interceptor.requests.any { request -> request.url.encodedPath.endsWith("/login/v2/poll") }
        }
        assertEquals(1, interceptor.requests.count { it.url.encodedPath.endsWith("/index.php/login/v2") })
        viewModel.cancelSignIn()
        assertEquals(NextcloudSignInState.Idle, viewModel.state.value)
    }

    @Test
    fun canceledAttemptCannotReplaceStorageFromImmediateRetry() {
        val interceptor = FlowInterceptor(pollResponses = listOf(
            200 to credentialsResponse(), 200 to credentialsResponse()
        ))
        val loginClient = loginClient(interceptor, wait = {})
        val finalizerCalls = AtomicInteger()
        val serverFactory: suspend (
            NextcloudLoginFlowClient.Credentials, String?, Long?
        ) -> NextcloudServer = { credentials, name, id ->
            if (finalizerCalls.getAndIncrement() == 0) {
                try {
                    awaitCancellation()
                } catch (_: CancellationException) {
                    // Simulate a non-cooperative finalizer that returns after cancellation.
                    Thread.sleep(25)
                }
            }
            fakeServer(credentials, name, id)
        }
        val viewModel = EditNextcloudViewModel(loginClient, serverFactory)
        viewModel.signIn("cloud.example", "stale name", 10L)
        awaitCondition { finalizerCalls.get() == 1 }

        viewModel.cancelSignIn()
        viewModel.signIn("cloud.example", "current name", 11L)
        awaitState(viewModel) { it is NextcloudSignInState.Success }
        val savedServer = viewModel.takeSuccessfulServer()!!

        assertEquals(11L, savedServer.id)
        assertEquals("current name", savedServer.customName)
        assertEquals(2, finalizerCalls.get())
    }

    @Test
    fun ocsFailureRetainsCredentialsForRetryWithoutRepeatingSingleUsePoll() {
        val interceptor = FlowInterceptor(
            pollResponses = listOf(200 to credentialsResponse()),
            ocsResponses = listOf(
                503 to "temporarily unavailable",
                200 to """{"ocs":{"meta":{"status":"ok","statuscode":100},"data":{"id":"uid"}}}"""
            )
        )
        val loginClient = loginClient(interceptor, wait = {})
        val serverFactory: suspend (
            NextcloudLoginFlowClient.Credentials, String?, Long?
        ) -> NextcloudServer = { credentials, name, id ->
            val uid = loginClient.fetchUserId(credentials)
            NextcloudServer(
                id, name, NextcloudLoginFlowClient.canonicalizeServerUrl(credentials.serverUrl.toString()),
                credentials.loginName, uid, "encrypted", "iv"
            )
        }
        val viewModel = EditNextcloudViewModel(loginClient, serverFactory)
        viewModel.signIn("cloud.example", "My cloud", null)

        awaitState(viewModel) { it is NextcloudSignInState.RetryAccount }
        assertEquals(1, interceptor.requests.count { it.url.encodedPath.endsWith("/login/v2/poll") })
        viewModel.retryAccountLookup()
        awaitState(viewModel) { it is NextcloudSignInState.Success }
        val success = viewModel.state.value as NextcloudSignInState.Success

        assertEquals("uid", success.server.userId)
        assertEquals(1, interceptor.requests.count { it.url.encodedPath.endsWith("/login/v2/poll") })
        assertEquals(success.server, viewModel.takeSuccessfulServer())
        assertNull(viewModel.takeSuccessfulServer())
        assertFalse(success.server.toString().contains("app-secret"))
    }

    private fun awaitState(
        viewModel: EditNextcloudViewModel,
        condition: (NextcloudSignInState) -> Boolean
    ) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!condition(viewModel.state.value) && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Timed out waiting for ViewModel state", condition(viewModel.state.value))
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Timed out waiting for condition", condition())
    }

    private fun loginClient(
        interceptor: FlowInterceptor,
        wait: suspend (Long) -> Unit
    ) = NextcloudLoginFlowClient(
        OkHttpClient.Builder().addInterceptor(interceptor).build(), wait = wait, pollIntervalMillis = 0
    )

    private fun fakeServer(
        credentials: NextcloudLoginFlowClient.Credentials,
        name: String?,
        id: Long?
    ) = NextcloudServer(
        id, name, NextcloudLoginFlowClient.canonicalizeServerUrl(credentials.serverUrl.toString()),
        credentials.loginName, "uid", "encrypted", "iv"
    )

    private class FlowInterceptor(
        private val pollResponses: List<Pair<Int, String>>,
        private val ocsResponses: List<Pair<Int, String>> = listOf(
            200 to """{"ocs":{"meta":{"status":"ok"},"data":{"id":"uid"}}}"""
        )
    ) : Interceptor {
        val requests = CopyOnWriteArrayList<Request>()
        private var pollIndex = 0
        private var ocsIndex = 0

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            requests += request
            val path = request.url.encodedPath
            return if (path.endsWith("/index.php/login/v2")) {
                response(request, 200, startResponse())
            } else if (path.endsWith("/login/v2/poll")) {
                val (code, body) = pollResponses[pollIndex++]
                response(request, code, body)
            } else if (path.endsWith("/ocs/v2.php/cloud/user")) {
                val (code, body) = ocsResponses[ocsIndex++]
                response(request, code, body)
            } else {
                throw IOException("Unexpected test request")
            }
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

        private fun startResponse() =
            """{"login":"https://cloud.example/flow/key","poll":{"token":"poll-token","endpoint":"https://cloud.example/login/v2/poll"}}"""

        private fun credentialsResponse() =
            """{"server":"https://cloud.example","loginName":"login","appPassword":"app-secret"}"""
    }
}
