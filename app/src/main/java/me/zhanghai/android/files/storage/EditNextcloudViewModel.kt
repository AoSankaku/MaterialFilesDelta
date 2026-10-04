/*
 * Copyright (c) 2026 Material Files contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.storage

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.runBlocking
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.provider.common.newDirectoryStream
import me.zhanghai.android.files.util.takeIfNotEmpty
import kotlin.random.Random

internal sealed class NextcloudSignInState {
    data object Idle : NextcloudSignInState()
    data object Starting : NextcloudSignInState()
    data object WaitingForBrowser : NextcloudSignInState()
    data object Finishing : NextcloudSignInState()
    data object RetryAccount : NextcloudSignInState()
    data object DuplicateAccount : NextcloudSignInState()
    data object Error : NextcloudSignInState()
    data class Success(val server: NextcloudServer) : NextcloudSignInState()
}

internal class EditNextcloudViewModel internal constructor(
    private val loginFlowClient: NextcloudLoginFlowClient = NextcloudLoginFlowClient(),
    private val sessionStore: NextcloudSignInAttemptStore = NextcloudSignInSessionStore(application),
    initialAttemptId: String? = null,
    private val serverFactory: suspend (
        NextcloudLoginFlowClient.Credentials, String?, Long?
    ) -> NextcloudServer = { credentials, name, id ->
        createNextcloudServer(loginFlowClient, credentials, name, id)
    }
) : ViewModel() {
    private val _state = MutableStateFlow<NextcloudSignInState>(NextcloudSignInState.Idle)
    val state = _state.asStateFlow()

    private val _browserRequest = MutableStateFlow<String?>(null)
    val browserRequest = _browserRequest.asStateFlow()

    private var signInJob: Job? = null
    private var currentAttemptId: String? = initialAttemptId
    private var currentAttempt: NextcloudSignInAttempt? = null
    private var loginUrl: String? = null
    private var credentials: NextcloudLoginFlowClient.Credentials? = null
    private var serverInput: String = ""
    private var displayName: String? = null
    private var storageId: Long? = null
    private var successConsumed = false
    private var operationGeneration = 0L

    /** Starts a new attempt or resumes the saved editor attempt; returns its Bundle-safe UUID. */
    fun signIn(serverUrl: String, name: String?, existingId: Long?): String {
        val normalizedInput = runCatching { NextcloudLoginFlowClient.canonicalizeServerUrl(serverUrl) }
            .getOrDefault(serverUrl.trim())
        if (signInJob?.isActive == true || _state.value is NextcloudSignInState.Success) {
            if (currentAttemptId != null && sameServerInput(serverInput, normalizedInput)) {
                return currentAttemptId!!
            }
            if (signInJob?.isActive == true) return currentAttemptId.orEmpty()
        }
        if (currentAttemptId != null) {
            val attempt = currentAttempt
            if (attempt == null || sameServerInput(attempt.serverInput, normalizedInput)) {
                resumeSavedAttempt()
                return currentAttemptId!!
            }
            cancelSignIn()
        }

        val generation = ++operationGeneration
        val attemptId = NextcloudSignInSessionStore.newAttemptId()
        currentAttemptId = attemptId
        currentAttempt = null
        serverInput = serverUrl
        displayName = name?.takeIfNotEmpty()
        storageId = existingId ?: Random.nextLong()
        credentials = null
        loginUrl = null
        successConsumed = false
        _state.value = NextcloudSignInState.Starting
        signInJob = viewModelScope.launch {
            try {
                val session = loginFlowClient.startSignIn(serverInput)
                if (generation != operationGeneration) return@launch
                val attempt = NextcloudSignInAttempt(
                    serverInput, displayName, checkNotNull(storageId), session = session,
                    expiresAtMillis = session.expiresAtMillis
                )
                if (!persistAttempt(attempt, generation)) return@launch
                if (generation != operationGeneration) return@launch
                loginUrl = session.loginUrl
                _state.value = NextcloudSignInState.WaitingForBrowser
                // The encrypted session is on disk before this event can launch the browser.
                _browserRequest.value = session.loginUrl
                pollAndFinish(attempt, generation)
            } catch (e: CancellationException) {
                throw e
            } catch (e: DuplicateWebDavStorageException) {
                if (generation == operationGeneration) _state.value = NextcloudSignInState.DuplicateAccount
            } catch (_: Exception) {
                if (generation == operationGeneration) {
                    if (currentAttempt == null) currentAttemptId = null
                    _state.value = if (currentAttempt?.credentials != null) {
                        NextcloudSignInState.RetryAccount
                    } else {
                        NextcloudSignInState.Error
                    }
                }
            } finally {
                if (generation == operationGeneration) signInJob = null
            }
        }
        return attemptId
    }

    /** Called when the editor returns to the foreground; it never reopens the browser itself. */
    fun resumeSavedAttempt() {
        val attemptId = currentAttemptId ?: return
        if (signInJob?.isActive == true || _state.value is NextcloudSignInState.Success) return
        val generation = ++operationGeneration
        _browserRequest.value = null
        _state.value = NextcloudSignInState.Starting
        signInJob = viewModelScope.launch {
            try {
                val attempt = sessionStore.read(attemptId)
                if (generation != operationGeneration) return@launch
                if (attempt == null) {
                    currentAttemptId = null
                    currentAttempt = null
                    credentials = null
                    loginUrl = null
                    _state.value = NextcloudSignInState.Error
                    return@launch
                }
                restoreAttempt(attempt)
                when {
                    attempt.session != null -> {
                        loginUrl = attempt.session.loginUrl
                        _state.value = NextcloudSignInState.WaitingForBrowser
                        pollAndFinish(attempt, generation)
                    }
                    attempt.credentials != null -> finishWithCredentials(attempt, generation)
                    attempt.completedServer != null -> {
                        successConsumed = false
                        _state.value = NextcloudSignInState.Success(attempt.completedServer)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: DuplicateWebDavStorageException) {
                if (generation == operationGeneration) _state.value = NextcloudSignInState.DuplicateAccount
            } catch (_: Exception) {
                if (generation == operationGeneration) {
                    _state.value = if (currentAttempt?.credentials != null) {
                        NextcloudSignInState.RetryAccount
                    } else {
                        NextcloudSignInState.Error
                    }
                }
            } finally {
                if (generation == operationGeneration) signInJob = null
            }
        }
    }

    fun reopenBrowser() {
        loginUrl?.let { _browserRequest.value = it }
    }

    fun takeBrowserRequest(): String? {
        val url = _browserRequest.value ?: return null
        _browserRequest.value = null
        return url
    }

    fun retryAccountLookup() {
        if (signInJob?.isActive == true) return
        val attempt = currentAttempt
        if (attempt?.credentials == null) {
            resumeSavedAttempt()
            return
        }
        launchAttempt(attempt, resumeCredentials = true)
    }

    fun cancelSignIn() {
        val attemptId = currentAttemptId
        ++operationGeneration
        signInJob?.cancel()
        signInJob = null
        if (attemptId != null) sessionStore.clear(attemptId)
        currentAttemptId = null
        currentAttempt = null
        credentials = null
        loginUrl = null
        serverInput = ""
        displayName = null
        storageId = null
        successConsumed = false
        _browserRequest.value = null
        _state.value = NextcloudSignInState.Idle
    }

    fun takeSuccessfulServer(): NextcloudServer? {
        val server = (_state.value as? NextcloudSignInState.Success)?.server ?: return null
        if (successConsumed) return null
        successConsumed = true
        return server
    }

    /** A saved attempt is acknowledged only after Storages.addOrReplace succeeds. */
    fun acknowledgeSuccessfulServer(server: NextcloudServer): Boolean {
        val completedServer = currentAttempt?.completedServer ?: return false
        if (completedServer !== server) return false
        val attemptId = currentAttemptId ?: return false
        sessionStore.clear(attemptId)
        currentAttemptId = null
        currentAttempt = null
        credentials = null
        loginUrl = null
        _state.value = NextcloudSignInState.Idle
        return true
    }

    fun storageSaveFailed(server: NextcloudServer) {
        if (currentAttempt?.completedServer !== server) return
        successConsumed = false
        _state.value = NextcloudSignInState.RetryAccount
    }

    fun storageSaveRejectedAsDuplicate(server: NextcloudServer) {
        if (currentAttempt?.completedServer !== server) return
        successConsumed = false
        _state.value = NextcloudSignInState.DuplicateAccount
    }

    private fun launchAttempt(attempt: NextcloudSignInAttempt, resumeCredentials: Boolean) {
        val generation = ++operationGeneration
        _state.value = NextcloudSignInState.Starting
        signInJob = viewModelScope.launch {
            try {
                if (resumeCredentials) finishWithCredentials(attempt, generation)
                else pollAndFinish(attempt, generation)
            } catch (e: CancellationException) {
                throw e
            } catch (_: DuplicateWebDavStorageException) {
                if (generation == operationGeneration) _state.value = NextcloudSignInState.DuplicateAccount
            } catch (_: Exception) {
                if (generation == operationGeneration) {
                    _state.value = if (currentAttempt?.credentials != null) {
                        NextcloudSignInState.RetryAccount
                    } else {
                        NextcloudSignInState.Error
                    }
                }
            } finally {
                if (generation == operationGeneration) signInJob = null
            }
        }
    }

    private suspend fun pollAndFinish(attempt: NextcloudSignInAttempt, generation: Long) {
        val session = attempt.session ?: return
        val attemptId = currentAttemptId ?: return
        val receivedCredentials = loginFlowClient.pollSignIn(session) { received ->
            // HTTP 200 consumes the poll token. Persist credentials on the response thread
            // before the cancellable continuation can be dispatched back to this ViewModel.
            runBlocking {
                sessionStore.write(
                    attemptId, attempt.copy(session = null, credentials = received)
                )
            }
        }
        if (generation != operationGeneration) return
        val credentialAttempt = attempt.copy(session = null, credentials = receivedCredentials)
        if (!persistAttempt(credentialAttempt, generation)) return
        credentials = receivedCredentials
        finishWithCredentials(credentialAttempt, generation)
    }

    private suspend fun finishWithCredentials(attempt: NextcloudSignInAttempt, generation: Long) {
        val attemptCredentials = attempt.credentials ?: return
        // Retain the one-use poll result durably before account or DAV validation starts.
        if (!persistAttempt(attempt, generation)) return
        _state.value = NextcloudSignInState.Finishing
        val server = serverFactory(attemptCredentials, attempt.displayName, attempt.storageId)
        if (generation != operationGeneration) return
        val completedAttempt = attempt.copy(credentials = null, completedServer = server)
        if (!persistAttempt(completedAttempt, generation)) return
        credentials = null
        loginUrl = null
        successConsumed = false
        _state.value = NextcloudSignInState.Success(server)
    }

    private suspend fun persistAttempt(attempt: NextcloudSignInAttempt, generation: Long): Boolean {
        if (generation != operationGeneration) return false
        val attemptId = currentAttemptId ?: return false
        if (!sessionStore.write(attemptId, attempt)) return false
        if (generation != operationGeneration || attemptId != currentAttemptId) return false
        restoreAttempt(attempt)
        return true
    }

    private fun restoreAttempt(attempt: NextcloudSignInAttempt) {
        currentAttempt = attempt
        serverInput = attempt.serverInput
        displayName = attempt.displayName
        storageId = attempt.storageId
        credentials = attempt.credentials
        loginUrl = attempt.session?.loginUrl
    }

    private fun sameServerInput(saved: String, candidate: String): Boolean = runCatching {
        NextcloudLoginFlowClient.canonicalizeServerUrl(saved) ==
            NextcloudLoginFlowClient.canonicalizeServerUrl(candidate)
    }.getOrDefault(saved.trim() == candidate.trim())

    override fun onCleared() {
        ++operationGeneration
        signInJob?.cancel()
        credentials = null
        loginUrl = null
        _browserRequest.value = null
        // The encrypted attempt belongs to the Fragment's saved UUID and survives process death.
    }
}

private suspend fun createNextcloudServer(
    loginFlowClient: NextcloudLoginFlowClient,
    credentials: NextcloudLoginFlowClient.Credentials,
    name: String?,
    id: Long?
): NextcloudServer {
    val userId = loginFlowClient.fetchUserId(credentials)
    val encrypted = NextcloudCredentialEncryption.encrypt(application, credentials.appPassword)
    val server = NextcloudServer(
        id, name, NextcloudLoginFlowClient.canonicalizeServerUrl(credentials.serverUrl.toString()),
        credentials.loginName, userId, encrypted.ciphertext, encrypted.iv
    )
    WebDavServerAuthenticator.checkNoDuplicate(server)
    runInterruptible(kotlinx.coroutines.Dispatchers.IO) {
        WebDavServerAuthenticator.addTransientNextcloudServer(server)
        try {
            server.path.newDirectoryStream().use { stream -> stream.toList() }
        } finally {
            WebDavServerAuthenticator.removeTransientNextcloudServer(server)
        }
    }
    return server
}
