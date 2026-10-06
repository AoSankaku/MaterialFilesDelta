/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.storage

import android.test.InstrumentationTestCase
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.app.defaultSharedPreferences
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.valueCompat
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/** Run the four phases in order, force-stopping only the disposable emulator app between them. */
@Suppress("DEPRECATION")
class NextcloudSignInRecoveryTest : InstrumentationTestCase() {
    fun testPreparePendingBrowserAuthorization() {
        val context = instrumentation.targetContext
        lateinit var sessionId: String
        val token = UUID.randomUUID().toString()
        val requests = CopyOnWriteArrayList<Request>()
        val interceptor = Interceptor { chain ->
            val request = chain.request()
            requests += request
            when (request.url.encodedPath) {
                "/index.php/login/v2" -> response(request, 200,
                    """{"login":"$BASE_URL/flow/authorize","poll":{"token":"$token","endpoint":"$BASE_URL/login/v2/poll"}}""")
                "/login/v2/poll" -> response(request, 404, "pending")
                else -> throw IOException("Unexpected recovery test request")
            }
        }
        val client = NextcloudLoginFlowClient(
            OkHttpClient.Builder().addInterceptor(interceptor).build(), wait = { awaitCancellation() }
        )
        val store = NextcloudSignInSessionStore(context)
        lateinit var viewModel: EditNextcloudViewModel
        instrumentation.runOnMainSync {
            viewModel = EditNextcloudViewModel(
                loginFlowClient = client, sessionStore = store,
                serverFactory = { _, _, _ -> error("Authorization is still pending") }
            )
            sessionId = viewModel.signIn(BASE_URL, "Recovery test Nextcloud", null)
        }
        awaitCondition { viewModel.state.value is NextcloudSignInState.WaitingForBrowser &&
            requests.any { it.url.encodedPath == "/login/v2/poll" } }
        instrumentation.runOnMainSync {
            assertEquals("$BASE_URL/flow/authorize", viewModel.takeBrowserRequest())
        }
        assertNotNull(runBlocking { store.read(sessionId) })
        val sessionFiles = context.noBackupFilesDir.walkTopDown()
            .filter { it.isFile && it.name.contains(sessionId) }.toList()
        assertTrue("The pending authorization must be durable", sessionFiles.isNotEmpty())
        sessionFiles.forEach { file ->
            assertFalse("A poll token must not appear in plaintext", file.readText().contains(token))
        }
        marker().writeText(sessionId)
        assertEquals(1, requests.count { it.url.encodedPath == "/index.php/login/v2" })
    }

    fun testResumeAuthorizationAndPersistBackgroundSuccess() {
        val context = instrumentation.targetContext
        val sessionId = marker().readLines().first()
        val password = UUID.randomUUID().toString()
        val requests = CopyOnWriteArrayList<Request>()
        val pollCount = java.util.concurrent.atomic.AtomicInteger()
        val interceptor = Interceptor { chain ->
            val request = chain.request()
            requests += request
            when (request.url.encodedPath) {
                "/login/v2/poll" -> {
                    if (pollCount.incrementAndGet() != 1) {
                        throw IOException("The credential response may only be consumed once")
                    }
                    response(request, 200,
                        """{"server":"$BASE_URL","loginName":"recovery-login","appPassword":"$password"}""")
                }
                "/ocs/v2.php/cloud/user" -> response(request, 200,
                    """{"ocs":{"meta":{"status":"ok"},"data":{"id":"recovery-uid"}}}""")
                else -> throw IOException("Starting another browser login is a regression")
            }
        }
        val client = NextcloudLoginFlowClient(
            OkHttpClient.Builder().addInterceptor(interceptor).build()
        )
        val store = NextcloudSignInSessionStore(context)
        lateinit var viewModel: EditNextcloudViewModel
        instrumentation.runOnMainSync {
            viewModel = EditNextcloudViewModel(
                loginFlowClient = client, sessionStore = store, initialAttemptId = sessionId,
                serverFactory = { credentials, name, id ->
                    val uid = client.fetchUserId(credentials)
                    val encrypted = NextcloudCredentialEncryption.encrypt(context, credentials.appPassword)
                    NextcloudServer(
                        id, name, BASE_URL, credentials.loginName, uid, encrypted.ciphertext, encrypted.iv
                    )
                }
            )
            viewModel.resumeSavedAttempt()
        }
        awaitCondition { viewModel.state.value is NextcloudSignInState.Success }
        val server = (viewModel.state.value as NextcloudSignInState.Success).server
        assertEquals("Recovery test Nextcloud", server.customName)
        assertEquals("recovery-uid", server.userId)
        assertNull(viewModel.browserRequest.value)
        assertEquals(1, requests.count { it.url.encodedPath == "/login/v2/poll" })
        assertEquals(0, requests.count { it.url.encodedPath == "/index.php/login/v2" })
        assertNotNull(runBlocking { store.read(sessionId) })
        context.noBackupFilesDir.walkTopDown()
            .filter { it.isFile && it.name.contains(sessionId) }.forEach { file ->
                assertFalse("Credentials must not appear in plaintext", file.readText().contains(password))
            }
        // Leave Success unconsumed, as when the editor is stopped behind the browser.
        marker().writeText("$sessionId\n${server.id}\n${digest(password)}")
    }

    fun testRestoreCompletedAuthorizationWithoutAnotherLogin() {
        val context = instrumentation.targetContext
        val values = marker().readLines()
        val sessionId = values[0]
        val expectedId = values[1].toLong()
        val expectedPasswordDigest = values[2]
        val requests = CopyOnWriteArrayList<Request>()
        val client = NextcloudLoginFlowClient(OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request()
            throw IOException("Completed authorization must not contact the login endpoint again")
        }.build())
        val store = NextcloudSignInSessionStore(context)
        lateinit var viewModel: EditNextcloudViewModel
        instrumentation.runOnMainSync {
            viewModel = EditNextcloudViewModel(
                loginFlowClient = client, sessionStore = store, initialAttemptId = sessionId,
                serverFactory = { _, _, _ -> error("Completed server must be restored directly") }
            )
            viewModel.resumeSavedAttempt()
        }
        awaitCondition { viewModel.state.value is NextcloudSignInState.Success }
        val server = (viewModel.state.value as NextcloudSignInState.Success).server
        assertEquals(expectedId, server.id)
        assertEquals(expectedPasswordDigest, digest(server.createAuthentication(context).password))
        instrumentation.runOnMainSync {
            assertEquals(server, viewModel.takeSuccessfulServer())
            assertNull(viewModel.takeSuccessfulServer())
            Storages.addOrReplace(server)
        }
        // Match the editor's durable registration before acknowledging its completed journal.
        assertTrue(runBlocking { withContext(Dispatchers.IO) { defaultSharedPreferences.edit().commit() } })
        instrumentation.runOnMainSync {
            viewModel.acknowledgeSuccessfulServer(server)
        }
        awaitCondition { runBlocking { store.read(sessionId) } == null }
        awaitCondition { context.noBackupFilesDir.walkTopDown().none {
            it.isFile && (it.name == sessionId || it.name == "$sessionId.bak" || it.name == "$sessionId.new")
        } }
        assertTrue("No repeated browser login or consumed poll is allowed", requests.isEmpty())
    }

    fun testRegisteredAccountSurvivesProcessDeathAfterAcknowledgement() {
        val context = instrumentation.targetContext
        val values = marker().readLines()
        val sessionId = values[0]
        val expectedId = values[1].toLong()
        lateinit var server: NextcloudServer
        instrumentation.runOnMainSync {
            server = Settings.STORAGES.valueCompat.filterIsInstance<NextcloudServer>()
                .single { it.id == expectedId }
            assertEquals(BASE_URL, server.baseServerUrl)
            assertEquals("recovery-uid", server.userId)
        }
        assertEquals(values[2], digest(server.createAuthentication(context).password))
        assertNull(runBlocking { NextcloudSignInSessionStore(context).read(sessionId) })
        instrumentation.runOnMainSync { Storages.remove(server) }
        assertTrue(runBlocking { withContext(Dispatchers.IO) { defaultSharedPreferences.edit().commit() } })
        marker().delete()
    }

    private fun marker() = File(instrumentation.targetContext.filesDir, "nextcloud-sign-in-recovery.txt")

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000L
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(20)
        assertTrue("Timed out waiting for persisted sign-in recovery", condition())
    }

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun response(request: Request, code: Int, body: String) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(code).message("test")
        .body(body.toResponseBody("application/json".toMediaType())).build()

    companion object {
        private const val BASE_URL = "https://recovery.example"
    }
}
