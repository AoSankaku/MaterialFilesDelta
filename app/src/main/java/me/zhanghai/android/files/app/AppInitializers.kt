/*
 * Copyright (c) 2020 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.app

import android.os.AsyncTask
import android.os.Build
import android.webkit.WebView
import jcifs.context.SingletonContext
import me.zhanghai.android.files.BuildConfig
import me.zhanghai.android.files.coil.initializeCoil
import me.zhanghai.android.files.cryptomator.CryptomatorSessions
import me.zhanghai.android.files.filejob.fileJobNotificationTemplate
import me.zhanghai.android.files.ftpserver.ftpServerServiceNotificationTemplate
import me.zhanghai.android.files.hiddenapi.HiddenApi
import me.zhanghai.android.files.provider.FileSystemProviders
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.FtpServerAuthenticator
import me.zhanghai.android.files.storage.SftpServerAuthenticator
import me.zhanghai.android.files.storage.SmbServerAuthenticator
import me.zhanghai.android.files.storage.StorageVolumeListLiveData
import me.zhanghai.android.files.storage.WebDavServerAuthenticator
import me.zhanghai.android.files.sync.SyncManager
import me.zhanghai.android.files.theme.custom.CustomThemeHelper
import me.zhanghai.android.files.theme.night.NightModeHelper
import java.util.Properties
import me.zhanghai.android.files.provider.ftp.client.Client as FtpClient
import me.zhanghai.android.files.provider.sftp.client.Client as SftpClient
import me.zhanghai.android.files.provider.smb.client.Client as SmbClient
import me.zhanghai.android.files.provider.webdav.client.Client as WebDavClient

internal enum class AppInitializerPolicy { REQUIRED, OPTIONAL }

internal data class AppInitializer(
    val name: String,
    val policy: AppInitializerPolicy,
    val initialize: () -> Unit
)

internal data class AppInitializationResult(val failedInitializer: String? = null)

internal val appInitializers = listOf(
    AppInitializer("cryptomator-sessions", AppInitializerPolicy.REQUIRED,
        ::initializeCryptomatorSessions),
    AppInitializer("firebase", AppInitializerPolicy.OPTIONAL, ::initializeFirebase),
    AppInitializer("hidden-api", AppInitializerPolicy.REQUIRED, ::disableHiddenApiChecks),
    AppInitializer("webview-debugging", AppInitializerPolicy.OPTIONAL,
        ::initializeWebViewDebugging),
    AppInitializer("coil", AppInitializerPolicy.OPTIONAL, ::initializeCoil),
    AppInitializer("filesystem-providers", AppInitializerPolicy.REQUIRED,
        ::initializeFileSystemProviders),
    AppInitializer("app-migrations", AppInitializerPolicy.REQUIRED, ::upgradeApp),
    AppInitializer("settings", AppInitializerPolicy.REQUIRED, ::initializeLiveDataObjects),
    AppInitializer("custom-theme", AppInitializerPolicy.REQUIRED, ::initializeCustomTheme),
    AppInitializer("night-mode", AppInitializerPolicy.REQUIRED, ::initializeNightMode),
    AppInitializer("notification-channels", AppInitializerPolicy.OPTIONAL,
        ::createNotificationChannels),
    AppInitializer("folder-sync", AppInitializerPolicy.OPTIONAL, SyncManager::initialize)
)

/** Runs required setup in order and never continues after a partially applied required setup. */
internal fun runAppInitializers(
    initializers: List<AppInitializer>,
    onRequiredFailure: (String, Throwable) -> Unit,
    onOptionalFailure: (String, Throwable) -> Unit
): AppInitializationResult {
    for (initializer in initializers) {
        try {
            initializer.initialize()
        } catch (throwable: Exception) {
            if (initializer.policy == AppInitializerPolicy.REQUIRED) {
                onRequiredFailure(initializer.name, throwable)
                return AppInitializationResult(initializer.name)
            }
            onOptionalFailure(initializer.name, throwable)
        } catch (throwable: LinkageError) {
            if (initializer.policy == AppInitializerPolicy.REQUIRED) {
                onRequiredFailure(initializer.name, throwable)
                return AppInitializationResult(initializer.name)
            }
            onOptionalFailure(initializer.name, throwable)
        }
    }
    return AppInitializationResult()
}

private fun initializeFirebase() {
//#ifdef NONFREE
    me.zhanghai.android.files.nonfree.FirebaseInitializer.initialize()
//#endif
}

private fun disableHiddenApiChecks() {
    HiddenApi.disableHiddenApiChecks()
}

private fun initializeWebViewDebugging() {
    if (BuildConfig.DEBUG) {
        WebView.setWebContentsDebuggingEnabled(true)
    }
}

private fun initializeFileSystemProviders() {
    FileSystemProviders.install()
    FileSystemProviders.overflowWatchEvents = true
    // NameServiceClientImpl.initCache() can perform network work, so keep it off the main thread.
    try {
        AsyncTask.THREAD_POOL_EXECUTOR.execute {
            try {
                SingletonContext.init(
                    Properties().apply {
                        setProperty("jcifs.netbios.cachePolicy", "0")
                        setProperty("jcifs.smb.client.maxVersion", "SMB1")
                    }
                )
            } catch (exception: RuntimeException) {
                StartupRecovery.recordRepair(application, "smb", exception)
            }
        }
    } catch (exception: RuntimeException) {
        StartupRecovery.recordRepair(application, "smb", exception)
    }
    FtpClient.authenticator = FtpServerAuthenticator
    SftpClient.authenticator = SftpServerAuthenticator
    SmbClient.authenticator = SmbServerAuthenticator
    WebDavClient.authenticator = WebDavServerAuthenticator
}

private fun initializeLiveDataObjects() {
    // Force initialization of LiveData objects so it won't happen on a background thread.
    StorageVolumeListLiveData.value
    Settings.FILE_LIST_DEFAULT_DIRECTORY.value
}

private fun initializeCustomTheme() {
    CustomThemeHelper.initialize(application)
}

private fun initializeNightMode() {
    NightModeHelper.initialize(application)
}

private fun createNotificationChannels() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        notificationManager.createNotificationChannels(
            listOf(
                backgroundActivityStartNotificationTemplate.channelTemplate,
                fileJobNotificationTemplate.channelTemplate,
                ftpServerServiceNotificationTemplate.channelTemplate
            ).map { it.create(application) }
        )
    }
}

private fun initializeCryptomatorSessions() {
    CryptomatorSessions.initialize(application)
}
