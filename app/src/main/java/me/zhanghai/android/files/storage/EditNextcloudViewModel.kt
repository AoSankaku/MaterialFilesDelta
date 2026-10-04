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
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.provider.common.newDirectoryStream
import me.zhanghai.android.files.util.takeIfNotEmpty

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
    private var loginUrl: String? = null
    private var credentials: NextcloudLoginFlowClient.Credentials? = null
    private var serverInput: String = ""
    private var displayName: String? = null
    private var storageId: Long? = null
    private var successConsumed = false
    private var operationGeneration = 0L

    fun signIn(serverUrl: String, name: String?, existingId: Long?) {
        if (signInJob?.isActive == true || _state.value is NextcloudSignInState.Success) return
        val generation = ++operationGeneration
        serverInput = serverUrl
        displayName = name?.takeIfNotEmpty()
        storageId = existingId
        credentials = null
        loginUrl = null
        successConsumed = false
        _state.value = NextcloudSignInState.Starting
        signInJob = viewModelScope.launch {
            try {
                val receivedCredentials = loginFlowClient.signIn(serverInput) { url ->
                    if (generation == operationGeneration) {
                        loginUrl = url
                        _state.value = NextcloudSignInState.WaitingForBrowser
                        _browserRequest.value = url
                    }
                }
                if (generation != operationGeneration) return@launch
                credentials = receivedCredentials
                finishWithCredentials(generation)
            } catch (e: CancellationException) {
                throw e
            } catch (_: DuplicateWebDavStorageException) {
                credentials = null
                _state.value = NextcloudSignInState.DuplicateAccount
            } catch (_: Exception) {
                if (generation == operationGeneration) _state.value = NextcloudSignInState.Error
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
        if (signInJob?.isActive == true || credentials == null) return
        val generation = ++operationGeneration
        signInJob = viewModelScope.launch {
            try {
                finishWithCredentials(generation)
            } catch (e: CancellationException) {
                throw e
            } catch (_: DuplicateWebDavStorageException) {
                credentials = null
                _state.value = NextcloudSignInState.DuplicateAccount
            } catch (_: Exception) {
                if (generation == operationGeneration) _state.value = NextcloudSignInState.RetryAccount
            } finally {
                if (generation == operationGeneration) signInJob = null
            }
        }
    }

    fun cancelSignIn() {
        ++operationGeneration
        signInJob?.cancel()
        signInJob = null
        credentials = null
        loginUrl = null
        _browserRequest.value = null
        _state.value = NextcloudSignInState.Idle
    }

    fun takeSuccessfulServer(): NextcloudServer? {
        val server = (_state.value as? NextcloudSignInState.Success)?.server ?: return null
        if (successConsumed) return null
        successConsumed = true
        return server
    }

    private suspend fun finishWithCredentials(generation: Long) {
        val signInCredentials = credentials ?: return
        _state.value = NextcloudSignInState.Finishing
        try {
            val server = serverFactory(signInCredentials, displayName, storageId)
            if (generation != operationGeneration) return
            _state.value = NextcloudSignInState.Success(server)
            credentials = null
            loginUrl = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: DuplicateWebDavStorageException) {
            throw e
        } catch (e: Exception) {
            if (generation == operationGeneration && credentials != null) {
                _state.value = NextcloudSignInState.RetryAccount
            } else {
                throw e
            }
        }
    }

    override fun onCleared() {
        ++operationGeneration
        signInJob?.cancel()
        credentials = null
        loginUrl = null
        _browserRequest.value = null
    }

    companion object {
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
