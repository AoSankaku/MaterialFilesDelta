/*
 * Copyright (c) 2026 Material Files contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.storage

import android.content.Context
import android.os.Parcel
import android.os.Parcelable
import android.util.AtomicFile
import android.util.Base64
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.app.appClassLoader
import me.zhanghai.android.files.util.use
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** One editor's in-progress browser sign-in; exactly one phase is present at a time. */
internal data class NextcloudSignInAttempt(
    val serverInput: String,
    val displayName: String?,
    val storageId: Long,
    val session: NextcloudLoginFlowClient.SignInSession? = null,
    val credentials: NextcloudLoginFlowClient.Credentials? = null,
    val completedServer: NextcloudServer? = null,
    val expiresAtMillis: Long
) {
    fun hasOnePhase(): Boolean =
        listOf(session != null, credentials != null, completedServer != null).count { it } == 1
}
internal interface NextcloudSignInAttemptStore {
    suspend fun read(attemptId: String): NextcloudSignInAttempt?

    /** Returns false if the attempt was explicitly cancelled while this write was queued. */
    suspend fun write(attemptId: String, attempt: NextcloudSignInAttempt): Boolean

    /** Immediately tombstones this id, then removes its file on the store's IO scope. */
    fun clear(attemptId: String)
}

internal interface NextcloudSignInPayloadCipher {
    fun encrypt(plaintext: String): NextcloudCredentialEncryption.EncryptedCredential

    fun decrypt(ciphertext: String, iv: String): String
}

/** Stores only encrypted records in no-backup storage; Bundle state carries the UUID alone. */
internal class NextcloudSignInSessionStore internal constructor(
    private val root: File,
    private val cipher: NextcloudSignInPayloadCipher,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO
) : NextcloudSignInAttemptStore {
    constructor(context: Context) : this(
        File(context.noBackupFilesDir, DIRECTORY_NAME),
        object : NextcloudSignInPayloadCipher {
            override fun encrypt(plaintext: String) =
                NextcloudCredentialEncryption.encryptText(context, plaintext)

            override fun decrypt(ciphertext: String, iv: String) =
                NextcloudCredentialEncryption.decryptText(context, ciphertext, iv)
        }
    )

    private val sharedState = getSharedState(root)
    private val mutex = sharedState.mutex
    private val cancelledIds = sharedState.cancelledIds

    override suspend fun read(attemptId: String): NextcloudSignInAttempt? {
        if (!isValidAttemptId(attemptId) || attemptId in cancelledIds) return null
        return mutex.withLock {
            withContext(ioDispatcher) {
                if (attemptId in cancelledIds) return@withContext null
                val attempt = readFile(attemptId)
                if (attempt != null && isExpired(attemptId, attempt)) {
                    deleteFile(attemptId)
                    null
                } else {
                    pruneExpiredOrphans(attemptId)
                    attempt
                }
            }
        }
    }

    override suspend fun write(attemptId: String, attempt: NextcloudSignInAttempt): Boolean {
        if (!isValidAttemptId(attemptId) || !attempt.hasOnePhase()) {
            throw IOException(SAFE_STORE_ERROR)
        }
        val plaintext = encodeAttempt(attempt)
        if (plaintext.toByteArray(Charsets.UTF_8).size > MAX_PLAINTEXT_BYTES) {
            throw IOException(SAFE_STORE_ERROR)
        }
        return mutex.withLock {
            withContext(ioDispatcher) {
                if (attemptId in cancelledIds) return@withContext false
                pruneExpiredOrphans(attemptId)
                // A delayed older operation for this UUID must never roll a consumed poll or
                // completed account back to an earlier phase.
                val previous = readFile(attemptId)
                if (previous != null && attemptPhase(attempt) < attemptPhase(previous)) {
                    return@withContext false
                }
                val encrypted = try {
                    cipher.encrypt(plaintext)
                } catch (_: Exception) {
                    throw IOException(SAFE_STORE_ERROR)
                }
                val envelope = JSONObject()
                    .put("version", FORMAT_VERSION)
                    .put("iv", encrypted.iv)
                    .put("ciphertext", encrypted.ciphertext)
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                if (envelope.size > MAX_FILE_BYTES) throw IOException(SAFE_STORE_ERROR)
                writeFile(attemptId, envelope)
                true
            }
        }
    }

    override fun clear(attemptId: String) {
        if (!isValidAttemptId(attemptId)) return
        cancelledIds += attemptId
        CLEAR_SCOPE.launch {
            mutex.withLock {
                withContext(ioDispatcher) { deleteFile(attemptId) }
            }
        }
    }

    private fun readFile(attemptId: String): NextcloudSignInAttempt? {
        val file = attemptFile(attemptId)
        if (!file.exists() && !File(file.path + ".bak").exists()) return null
        return try {
            // openRead first so AtomicFile can recover a .bak after an interrupted write.
            val bytes = AtomicFile(file).openRead().use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count == -1) break
                    total += count
                    if (total > MAX_FILE_BYTES) throw IOException(SAFE_STORE_ERROR)
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            if (bytes.isEmpty()) throw IOException(SAFE_STORE_ERROR)
            val envelope = JSONObject(bytes.toString(Charsets.UTF_8))
            if (envelope.getInt("version") != FORMAT_VERSION) throw IOException(SAFE_STORE_ERROR)
            val plaintext = cipher.decrypt(envelope.getString("ciphertext"), envelope.getString("iv"))
            if (plaintext.toByteArray(Charsets.UTF_8).size > MAX_PLAINTEXT_BYTES) {
                throw IOException(SAFE_STORE_ERROR)
            }
            decodeAttempt(plaintext).takeIf { it.hasOnePhase() }
        } catch (_: Exception) {
            deleteFile(attemptId)
            null
        }
    }

    private fun writeFile(attemptId: String, bytes: ByteArray) {
        val file = attemptFile(attemptId)
        val atomicFile = AtomicFile(file)
        val output = try {
            root.mkdirs()
            atomicFile.startWrite()
        } catch (_: IOException) {
            throw IOException(SAFE_STORE_ERROR)
        }
        try {
            output.write(bytes)
            atomicFile.finishWrite(output)
        } catch (_: Exception) {
            atomicFile.failWrite(output)
            throw IOException(SAFE_STORE_ERROR)
        }
    }

    private fun deleteFile(attemptId: String) {
        AtomicFile(attemptFile(attemptId)).delete()
    }

    private fun pruneExpiredOrphans(activeAttemptId: String) {
        if (!root.isDirectory) return
        root.listFiles()?.asSequence()
            ?.filter { it.isFile && isValidAttemptId(it.name) && it.name != activeAttemptId }
            ?.forEach { file ->
                val attempt = readFile(file.name)
                if (attempt == null || isExpired(file.name, attempt)) {
                    deleteFile(file.name)
                }
            }
    }

    private fun encodeAttempt(attempt: NextcloudSignInAttempt): String {
        validateAttempt(attempt)
        val json = JSONObject()
            .put("version", PAYLOAD_VERSION)
            .put("serverInput", attempt.serverInput)
            .put("displayName", attempt.displayName ?: JSONObject.NULL)
            .put("storageId", attempt.storageId)
            .put("expiresAt", attempt.expiresAtMillis)
        when {
            attempt.session != null -> {
                val session = attempt.session
                json.put("phase", "session")
                    .put("baseUrl", session.baseUrl)
                    .put("loginUrl", session.loginUrl)
                    .put("pollEndpoint", session.pollEndpoint)
                    .put("pollToken", session.pollToken)
                    .put("expiresAt", session.expiresAtMillis)
            }
            attempt.credentials != null -> {
                val credentials = attempt.credentials
                json.put("phase", "credentials")
                    .put("credentialsServerUrl", credentials.serverUrl.toString())
                    .put("loginName", credentials.loginName)
                    .put("appPassword", credentials.appPassword)
            }
            attempt.completedServer != null -> {
                val parcelledServer = Parcel.obtain().use { parcel ->
                    parcel.writeParcelable(attempt.completedServer, 0)
                    Base64.encodeToString(parcel.marshall(), Base64.NO_WRAP)
                }
                json.put("phase", "server").put("server", parcelledServer)
            }
        }
        return json.toString()
    }

    private fun decodeAttempt(plaintext: String): NextcloudSignInAttempt {
        val json = JSONObject(plaintext)
        if (json.getInt("version") != PAYLOAD_VERSION) throw JSONException("Unsupported payload")
        val serverInput = json.getString("serverInput")
        val displayName = if (json.isNull("displayName")) null else json.getString("displayName")
        val storageId = json.getLong("storageId")
        val expiresAtMillis = json.getLong("expiresAt")
        val phase = json.getString("phase")
        val session: NextcloudLoginFlowClient.SignInSession?
        val credentials: NextcloudLoginFlowClient.Credentials?
        val server: NextcloudServer?
        when (phase) {
            "session" -> {
                session = NextcloudLoginFlowClient.SignInSession(
                    json.getString("baseUrl"), json.getString("loginUrl"),
                    json.getString("pollEndpoint"), json.getString("pollToken"), expiresAtMillis
                )
                credentials = null
                server = null
            }
            "credentials" -> {
                session = null
                val serverUrl = json.getString("credentialsServerUrl").toHttpUrlOrNull()
                    ?: throw JSONException("Invalid credentials URL")
                credentials = NextcloudLoginFlowClient.Credentials(
                    serverUrl, json.getString("loginName"), json.getString("appPassword")
                )
                server = null
            }
            "server" -> {
                session = null
                credentials = null
                val bytes = Base64.decode(json.getString("server"), Base64.NO_WRAP)
                server = Parcel.obtain().use { parcel ->
                    parcel.unmarshall(bytes, 0, bytes.size)
                    parcel.setDataPosition(0)
                    parcel.readParcelable<Parcelable>(appClassLoader) as? NextcloudServer
                        ?: throw JSONException("Invalid completed server")
                }
            }
            else -> throw JSONException("Invalid phase")
        }
        return NextcloudSignInAttempt(
            serverInput, displayName, storageId, session, credentials, server, expiresAtMillis
        ).also(::validateAttempt)
    }

    private fun validateAttempt(attempt: NextcloudSignInAttempt) {
        if (!attempt.hasOnePhase() || attempt.serverInput.isEmpty() || attempt.serverInput.length > MAX_FIELD_LENGTH ||
            (attempt.displayName?.length ?: 0) > MAX_FIELD_LENGTH ||
            attempt.expiresAtMillis <= 0
        ) {
            throw IOException(SAFE_STORE_ERROR)
        }
        attempt.session?.let { session ->
            if (session.baseUrl.length > MAX_FIELD_LENGTH || session.loginUrl.length > MAX_FIELD_LENGTH ||
                session.pollEndpoint.length > MAX_FIELD_LENGTH || session.pollToken.isEmpty() ||
                session.pollToken.length > MAX_FIELD_LENGTH || session.expiresAtMillis != attempt.expiresAtMillis
            ) {
                throw IOException(SAFE_STORE_ERROR)
            }
        }
        attempt.credentials?.let { credentials ->
            if (credentials.loginName.isEmpty() || credentials.loginName.length > MAX_FIELD_LENGTH ||
                credentials.appPassword.isEmpty() || credentials.appPassword.length > MAX_FIELD_LENGTH ||
                credentials.serverUrl.toString().length > MAX_FIELD_LENGTH
            ) {
                throw IOException(SAFE_STORE_ERROR)
            }
        }
    }

    private fun isExpired(attemptId: String, attempt: NextcloudSignInAttempt): Boolean = when {
        attempt.session != null -> attempt.expiresAtMillis <= nowMillis()
        attempt.credentials != null -> attemptFile(attemptId).lastModified() <
            nowMillis() - ORPHAN_MAX_AGE_MILLIS
        else -> false
    }

    private fun attemptPhase(attempt: NextcloudSignInAttempt): Int = when {
        attempt.session != null -> 1
        attempt.credentials != null -> 2
        attempt.completedServer != null -> 3
        else -> 0
    }

    private fun attemptFile(attemptId: String) = File(root, attemptId)

    companion object {
        private const val DIRECTORY_NAME = "nextcloud-sign-in"
        private const val FORMAT_VERSION = 1
        private const val PAYLOAD_VERSION = 1
        private const val MAX_FIELD_LENGTH = 16 * 1024
        private const val MAX_PLAINTEXT_BYTES = 64 * 1024
        private const val MAX_FILE_BYTES = 96 * 1024
        private const val ORPHAN_MAX_AGE_MILLIS = 30L * 24 * 60 * 60 * 1000
        private const val SAFE_STORE_ERROR = "Nextcloud sign-in could not be saved. Sign in again."
        private val CLEAR_SCOPE = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val SHARED_STATES = ConcurrentHashMap<String, SharedState>()

        private class SharedState {
            val mutex = Mutex()
            val cancelledIds = ConcurrentHashMap.newKeySet<String>()
        }

        private fun getSharedState(root: File): SharedState =
            SHARED_STATES.computeIfAbsent(root.absolutePath) { SharedState() }

        fun newAttemptId(): String = UUID.randomUUID().toString()

        fun isValidAttemptId(attemptId: String): Boolean = try {
            UUID.fromString(attemptId).toString() == attemptId
        } catch (_: IllegalArgumentException) {
            false
        }
    }
}
