/*
 * Copyright (c) 2026 Material Files contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.storage

import android.util.Base64
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class NextcloudSignInSessionStoreTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test
    fun sessionAndCompletedServerAreEncryptedAndRoundTripWithStableId() = runBlocking {
        val cipher = TestCipher()
        val store = newStore(cipher)
        val attemptId = UUID.randomUUID().toString()
        val sessionAttempt = sessionAttempt()

        assertTrue(store.write(attemptId, sessionAttempt))
        val record = File(temporaryFolder.root, attemptId).readText()
        assertFalse(record.contains("private-poll-token"))
        assertSessionAttemptEquals(sessionAttempt, store.read(attemptId)!!)

        val server = NextcloudServer(
            -44, "My cloud", "https://cloud.example", "login", "uid", "encrypted-password", "iv"
        )
        val completed = sessionAttempt.copy(session = null, completedServer = server)
        assertTrue(store.write(attemptId, completed))
        val restored = store.read(attemptId)!!
        assertEquals(server.id, restored.completedServer!!.id)
        assertEquals(server.customName, restored.completedServer.customName)
    }

    @Test
    fun missingExpiredAndCorruptRecordsFailClosedAndMissingReadDoesNotUseCipher() = runBlocking {
        val cipher = TestCipher()
        val store = newStore(cipher, nowMillis = { 1000L })
        val missingId = UUID.randomUUID().toString()
        assertNull(store.read(missingId))
        assertEquals(0, cipher.decryptCalls.get())

        val expiredId = UUID.randomUUID().toString()
        assertTrue(store.write(expiredId, sessionAttempt().copy(
            session = sessionAttempt().session!!.let {
                NextcloudLoginFlowClient.SignInSession(
                    it.baseUrl, it.loginUrl, it.pollEndpoint, it.pollToken, 999L
                )
            },
            expiresAtMillis = 999L
        )))
        assertNull(store.read(expiredId))
        assertFalse(File(temporaryFolder.root, expiredId).exists())

        val credentialsId = UUID.randomUUID().toString()
        val credentialsAttempt = sessionAttempt().copy(
            session = null,
            credentials = NextcloudLoginFlowClient.Credentials(
                "https://cloud.example".toHttpUrl(), "login", "stored-app-password"
            ),
            expiresAtMillis = 999L
        )
        assertTrue(store.write(credentialsId, credentialsAttempt))
        assertEquals("stored-app-password", store.read(credentialsId)!!.credentials!!.appPassword)

        val corruptId = UUID.randomUUID().toString()
        File(temporaryFolder.root, corruptId).writeText("not an atomic envelope")
        assertNull(store.read(corruptId))
        assertFalse(File(temporaryFolder.root, corruptId).exists())
    }

    @Test
    fun clearTombstoneRejectsQueuedWrites() = runBlocking {
        val store = newStore()
        val attemptId = UUID.randomUUID().toString()
        assertTrue(store.write(attemptId, sessionAttempt()))

        store.clear(attemptId)

        assertFalse(store.write(attemptId, sessionAttempt()))
        assertNull(store.read(attemptId))
    }

    @Test
    fun staleSessionWriteCannotRollCompletedRecordBack() = runBlocking {
        val store = newStore()
        val attemptId = UUID.randomUUID().toString()
        val server = NextcloudServer(
            -44L, "My cloud", "https://cloud.example", "login", "uid", "encrypted-password", "iv"
        )
        val completed = sessionAttempt().copy(session = null, completedServer = server)
        assertTrue(store.write(attemptId, completed))

        assertFalse(store.write(attemptId, sessionAttempt()))
        assertEquals(server.id, store.read(attemptId)!!.completedServer!!.id)
    }

    @Test
    fun atomicFileRecoversBackupWithoutTrustingMissingOrTruncatedBase() = runBlocking {
        val store = newStore()
        val attemptId = UUID.randomUUID().toString()
        val attempt = sessionAttempt()
        assertTrue(store.write(attemptId, attempt))
        val base = File(temporaryFolder.root, attemptId)
        val backup = File(base.path + ".bak")

        base.copyTo(backup, overwrite = true)
        base.delete()
        assertSessionAttemptEquals(attempt, store.read(attemptId)!!)

        base.copyTo(backup, overwrite = true)
        base.writeText("truncated")
        assertSessionAttemptEquals(attempt, store.read(attemptId)!!)
    }

    @Test
    fun payloadOverLimitIsRejectedBeforeWriting() = runBlocking {
        val store = newStore()
        val attemptId = UUID.randomUUID().toString()
        val tooLarge = sessionAttempt().copy(
            session = sessionAttempt().session!!.let {
                NextcloudLoginFlowClient.SignInSession(
                    it.baseUrl, it.loginUrl, it.pollEndpoint, "x".repeat(70 * 1024), it.expiresAtMillis
                )
            }
        )

        try {
            store.write(attemptId, tooLarge)
            throw AssertionError("Expected an oversized record to be rejected")
        } catch (_: IOException) {
            assertFalse(File(temporaryFolder.root, attemptId).exists())
        }
    }

    private fun newStore(
        cipher: TestCipher = TestCipher(),
        nowMillis: () -> Long = { 10_000L }
    ) = NextcloudSignInSessionStore(temporaryFolder.root, cipher, nowMillis)

    private fun sessionAttempt(): NextcloudSignInAttempt {
        val expiry = 2_000_000L
        return NextcloudSignInAttempt(
            "https://cloud.example", "My cloud", 73L,
            session = NextcloudLoginFlowClient.SignInSession(
                "https://cloud.example", "https://cloud.example/flow/key",
                "https://cloud.example/login/v2/poll", "private-poll-token", expiry
            ),
            expiresAtMillis = expiry
        )
    }

    private fun assertSessionAttemptEquals(expected: NextcloudSignInAttempt, actual: NextcloudSignInAttempt) {
        val expectedSession = checkNotNull(expected.session)
        val actualSession = checkNotNull(actual.session)
        assertEquals(expected.serverInput, actual.serverInput)
        assertEquals(expected.displayName, actual.displayName)
        assertEquals(expected.storageId, actual.storageId)
        assertEquals(expected.expiresAtMillis, actual.expiresAtMillis)
        assertEquals(expectedSession.baseUrl, actualSession.baseUrl)
        assertEquals(expectedSession.loginUrl, actualSession.loginUrl)
        assertEquals(expectedSession.pollEndpoint, actualSession.pollEndpoint)
        assertEquals(expectedSession.pollToken, actualSession.pollToken)
    }

    private class TestCipher : NextcloudSignInPayloadCipher {
        val decryptCalls = AtomicInteger()

        override fun encrypt(plaintext: String) = NextcloudCredentialEncryption.EncryptedCredential(
            Base64.encodeToString(plaintext.toByteArray(Charsets.UTF_8), Base64.NO_WRAP), "test-iv"
        )

        override fun decrypt(ciphertext: String, iv: String): String {
            decryptCalls.incrementAndGet()
            return Base64.decode(ciphertext, Base64.NO_WRAP).toString(Charsets.UTF_8)
        }
    }
}
