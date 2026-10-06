/*
 * Copyright (c) 2026 Material Files contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.storage

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import me.zhanghai.android.files.app.defaultSharedPreferences
import me.zhanghai.android.files.R
import me.zhanghai.android.files.databinding.EditNextcloudFragmentBinding
import me.zhanghai.android.files.util.ParcelableArgs
import me.zhanghai.android.files.util.args
import me.zhanghai.android.files.util.finish
import me.zhanghai.android.files.util.hideTextInputLayoutErrorOnTextChange
import me.zhanghai.android.files.util.setResult
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.util.takeIfNotEmpty
import me.zhanghai.android.files.util.viewModels

class EditNextcloudFragment : Fragment() {
    private val args by args<Args>()
    private var signInAttemptId: String? = null
    private val viewModel by viewModels {
        {
            EditNextcloudViewModel(
                sessionStore = NextcloudSignInSessionStore(requireContext()),
                initialAttemptId = signInAttemptId
            )
        }
    }
    private lateinit var binding: EditNextcloudFragmentBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        signInAttemptId = savedInstanceState?.getString(SAVED_ATTEMPT_ID)

        lifecycleScope.launchWhenStarted {
            viewModel.browserRequest.collect {
                viewModel.takeBrowserRequest()?.let(::openBrowser)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.resumeSavedAttempt()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        signInAttemptId?.let { outState.putString(SAVED_ATTEMPT_ID, it) }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        if (activity?.isFinishing == true) viewModel.cancelSignIn()
        super.onDestroy()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = EditNextcloudFragmentBinding.inflate(inflater, container, false)
        .also { binding = it }
        .root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val activity = requireActivity() as AppCompatActivity
        activity.lifecycleScope.launchWhenCreated {
            activity.setSupportActionBar(binding.toolbar)
            activity.supportActionBar!!.setDisplayHomeAsUpEnabled(true)
            activity.setTitle(
                if (args.server != null) R.string.storage_edit_nextcloud_title_edit
                else R.string.storage_edit_nextcloud_title_add
            )
        }

        binding.serverUrlEdit.hideTextInputLayoutErrorOnTextChange(binding.serverUrlLayout)
        binding.nameEdit.hideTextInputLayoutErrorOnTextChange(binding.nameLayout)
        binding.signInButton.setOnClickListener { beginSignIn() }
        binding.openBrowserButton.setOnClickListener { viewModel.reopenBrowser() }
        binding.retryButton.setOnClickListener { viewModel.retryAccountLookup() }
        binding.cancelButton.setOnClickListener {
            viewModel.cancelSignIn()
            finish()
        }
        binding.saveNameButton.setOnClickListener { saveName() }
        binding.removeButton.setOnClickListener { remove() }
        binding.saveNameButton.isVisible = args.server != null
        binding.removeButton.isVisible = args.server != null

        if (savedInstanceState == null) {
            args.server?.let { server ->
                binding.serverUrlEdit.setText(server.baseServerUrl)
                binding.nameEdit.setText(server.customName)
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { render(it) }
            }
        }
    }

    private fun beginSignIn() {
        binding.serverUrlLayout.error = null
        val serverUrl = binding.serverUrlEdit.text.toString().takeIfNotEmpty()
        if (serverUrl == null) {
            binding.serverUrlLayout.error = getString(R.string.storage_edit_nextcloud_url_error_empty)
            binding.serverUrlEdit.requestFocus()
            return
        }
        try {
            NextcloudLoginFlowClient.parseServerUrl(serverUrl)
        } catch (_: IllegalArgumentException) {
            binding.serverUrlLayout.error = getString(R.string.storage_edit_nextcloud_url_error_invalid)
            binding.serverUrlEdit.requestFocus()
            return
        }
        signInAttemptId = viewModel.signIn(serverUrl, binding.nameEdit.text.toString(), args.server?.id)
    }

    private fun saveName() {
        val server = args.server ?: return
        val enteredUrl = binding.serverUrlEdit.text.toString()
        val canonicalUrl = try {
            NextcloudLoginFlowClient.canonicalizeServerUrl(enteredUrl)
        } catch (_: IllegalArgumentException) {
            binding.serverUrlLayout.error = getString(R.string.storage_edit_nextcloud_url_error_invalid)
            return
        }
        if (canonicalUrl != server.baseServerUrl) {
            binding.serverUrlLayout.error = getString(R.string.storage_edit_nextcloud_url_reauth_required)
            return
        }
        try {
            Storages.replace(server.withCustomName(binding.nameEdit.text.toString().takeIfNotEmpty()))
        } catch (_: DuplicateWebDavStorageException) {
            showToast(R.string.storage_duplicate_webdav_account)
            return
        }
        setResult(Activity.RESULT_OK)
        finish()
    }

    private fun remove() {
        val server = args.server ?: return
        Storages.remove(server)
        setResult(Activity.RESULT_OK)
        finish()
    }

    private suspend fun render(state: NextcloudSignInState) {
        val isBusy = state is NextcloudSignInState.Starting || state is NextcloudSignInState.Finishing
        val isSigningIn = isBusy || state is NextcloudSignInState.WaitingForBrowser ||
            state is NextcloudSignInState.RetryAccount
        binding.progress.isVisible = isBusy
        binding.signInButton.isEnabled = !isSigningIn
        binding.openBrowserButton.isVisible = state is NextcloudSignInState.WaitingForBrowser
        binding.retryButton.isVisible = state is NextcloudSignInState.RetryAccount
        binding.saveNameButton.isEnabled = !isSigningIn
        binding.removeButton.isEnabled = !isSigningIn
        binding.serverUrlEdit.isEnabled = !isSigningIn
        binding.nameEdit.isEnabled = !isSigningIn
        binding.cancelButton.isEnabled = true
        binding.statusText.text = when (state) {
            NextcloudSignInState.WaitingForBrowser -> getString(R.string.storage_edit_nextcloud_waiting)
            NextcloudSignInState.Finishing -> getString(R.string.storage_edit_nextcloud_finishing)
            NextcloudSignInState.RetryAccount -> getString(R.string.storage_edit_nextcloud_retry_account_help)
            NextcloudSignInState.DuplicateAccount ->
                getString(R.string.storage_edit_nextcloud_duplicate_account)
            NextcloudSignInState.Error -> getString(R.string.storage_edit_nextcloud_sign_in_error)
            else -> getString(R.string.storage_edit_nextcloud_help)
        }
        when (state) {
            is NextcloudSignInState.Success -> {
                viewModel.takeSuccessfulServer()?.let { server ->
                    try {
                        Storages.addOrReplace(server)
                    } catch (_: DuplicateWebDavStorageException) {
                        viewModel.storageSaveRejectedAsDuplicate(server)
                        showToast(R.string.storage_duplicate_webdav_account)
                        return
                    }
                    try {
                        // Storages uses SharedPreferences.apply(); commit waits for its writes so
                        // the encrypted completion journal is cleared only after durable storage.
                        val settingsSaved = withContext(Dispatchers.IO) {
                            defaultSharedPreferences.edit().commit()
                        }
                        if (!settingsSaved || !viewModel.acknowledgeSuccessfulServer(server)) {
                            viewModel.storageSaveFailed(server)
                            return
                        }
                    } catch (e: CancellationException) {
                        // repeatOnLifecycle cancels this render while the browser is foregrounded.
                        // Make Success consumable again; the persisted completed server is replayed.
                        viewModel.storageSaveFailed(server)
                        throw e
                    }
                    signInAttemptId = null
                    setResult(Activity.RESULT_OK)
                    finish()
                }
            }
            else -> Unit
        }
    }

    private fun openBrowser(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            viewModel.cancelSignIn()
            showToast(R.string.storage_edit_nextcloud_browser_unavailable)
        }
    }

    @Parcelize
    class Args(val server: NextcloudServer? = null) : ParcelableArgs

    companion object {
        private const val SAVED_ATTEMPT_ID = "nextcloud_sign_in_attempt_id"
    }
}
