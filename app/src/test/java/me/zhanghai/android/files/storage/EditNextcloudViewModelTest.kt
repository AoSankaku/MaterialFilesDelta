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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class EditNextcloudViewModelTest {
    @Test
    fun browserRequestIsRetainedUntilConsumedAndCanBeReopenedOnce() {
        val interceptor = FlowInterceptor(pollResponses = listOf(404 to "pending"))
        val loginClient = loginClient(interceptor, wait = { awaitCancellation() })
        val viewModel = EditNextcloudViewModel(loginClient, MemoryAttemptStore()) { credentials, name, id ->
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
        val viewModel = EditNextcloudViewModel(loginClient, MemoryAttemptStore()) { credentials, name, id ->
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
        val viewModel = EditNextcloudViewModel(loginClient, MemoryAttemptStore(), serverFactory = serverFactory)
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
        val store = MemoryAttemptStore()
        val firstViewModel = EditNextcloudViewModel(loginClient, store, serverFactory = serverFactory)
        val attemptId = firstViewModel.signIn("cloud.example", "My cloud", null)

        awaitState(firstViewModel) { it is NextcloudSignInState.RetryAccount }
        assertEquals(1, interceptor.requests.count { it.url.encodedPath.endsWith("/login/v2/poll") })
        val restoredViewModel = EditNextcloudViewModel(
            loginClient, store, initialAttemptId = attemptId, serverFactory = serverFactory
        )
        restoredViewModel.resumeSavedAttempt()
        awaitState(restoredViewModel) { it is NextcloudSignInState.RetryAccount }
        restoredViewModel.retryAccountLookup()
        awaitState(restoredViewModel) { it is NextcloudSignInState.Success }
        val success = restoredViewModel.state.value as NextcloudSignInState.Success

        assertEquals("uid", success.server.userId)
        assertEquals(1, interceptor.requests.count { it.url.encodedPath.endsWith("/login/v2/poll") })
        assertEquals(success.server, restoredViewModel.takeSuccessfulServer())
        assertNull(restoredViewModel.takeSuccessfulServer())
        assertFalse(success.server.toString().contains("app-secret"))
    }

    @Test
    fun recreatedPendingAttemptResumesOriginalPollSessionWithoutStartingAnotherLogin() {
        val interceptor = FlowInterceptor(pollResponses = listOf(404 to "pending", 200 to credentialsResponse()))
        val loginClient = loginClient(interceptor, wait = { awaitCancellation() })
        val store = MemoryAttemptStore()
        val firstViewModel = EditNextcloudViewModel(loginClient, store) { credentials, name, id ->
            fakeServer(credentials, name, id)
        }
        val attemptId = firstViewModel.signIn("cloud.example", "Saved name", 71L)
        awaitState(firstViewModel) { it is NextcloudSignInState.WaitingForBrowser }
        awaitCondition {
            interceptor.requests.any { request -> request.url.encodedPath.endsWith("/login/v2/poll") }
        }

        val restoredViewModel = EditNextcloudViewModel(
            loginClient, store, initialAttemptId = attemptId
        ) { credentials, name, id -> fakeServer(credentials, name, id) }
        restoredViewModel.resumeSavedAttempt()
        awaitState(restoredViewModel) { it is NextcloudSignInState.Success }

        assertEquals(1, interceptor.requests.count { it.url.encodedPath.endsWith("/index.php/login/v2") })
        assertEquals(2, interceptor.requests.count { it.url.encodedPath.endsWith("/login/v2/poll") })
        val server = restoredViewModel.takeSuccessfulServer()!!
        assertEquals(71L, server.id)
        assertEquals("Saved name", server.customName)
        assertNull(restoredViewModel.takeSuccessfulServer())
        assertTrue(restoredViewModel.acknowledgeSuccessfulServer(server))
        assertNull(store.values[attemptId])
    }

    @Test
    fun recreatedCompletedAttemptKeepsServerIdAndCanBeConsumedUntilAcknowledged() {
        val store = MemoryAttemptStore()
        val attemptId = NextcloudSignInSessionStore.newAttemptId()
        val server = NextcloudServer(
            -71L, "Saved name", "https://cloud.example", "login", "uid", "ciphertext", "iv"
        )
        store.values[attemptId] = NextcloudSignInAttempt(
            "https://cloud.example", "Saved name", server.id,
            completedServer = server, expiresAtMillis = Long.MAX_VALUE
        )
        val interceptor = FlowInterceptor(pollResponses = listOf(404 to "pending"))
        val viewModel = EditNextcloudViewModel(
            loginFlowClient = loginClient(interceptor, wait = { awaitCancellation() }),
            sessionStore = store,
            initialAttemptId = attemptId
        )

        viewModel.resumeSavedAttempt()
        awaitState(viewModel) { it is NextcloudSignInState.Success }
        val restored = (viewModel.state.value as NextcloudSignInState.Success).server
        assertEquals(server.id, restored.id)
        assertEquals(server.customName, restored.customName)
        assertEquals(restored, viewModel.takeSuccessfulServer())
        assertNull(viewModel.takeSuccessfulServer())
        viewModel.storageSaveFailed(restored)
        viewModel.retryAccountLookup()
        awaitState(viewModel) { it is NextcloudSignInState.Success }
        assertEquals(restored, viewModel.takeSuccessfulServer())
        assertTrue(viewModel.acknowledgeSuccessfulServer(restored))
        assertNull(store.values[attemptId])
        viewModel.signIn("cloud.example", "New attempt", null)
        awaitState(viewModel) { it is NextcloudSignInState.WaitingForBrowser }
        viewModel.storageSaveFailed(restored)
        viewModel.storageSaveRejectedAsDuplicate(restored)
        assertTrue(viewModel.state.value is NextcloudSignInState.WaitingForBrowser)
        viewModel.cancelSignIn()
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

    private class MemoryAttemptStore : NextcloudSignInAttemptStore {
        val values = ConcurrentHashMap<String, NextcloudSignInAttempt>()
        private val cancelledIds = ConcurrentHashMap.newKeySet<String>()

        override suspend fun read(attemptId: String): NextcloudSignInAttempt? =
            if (attemptId in cancelledIds) null else values[attemptId]

        override suspend fun write(attemptId: String, attempt: NextcloudSignInAttempt): Boolean {
            if (attemptId in cancelledIds) return false
            values[attemptId] = attempt
            return true
        }

        override fun clear(attemptId: String) {
            cancelledIds += attemptId
            values.remove(attemptId)
        }
    }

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
