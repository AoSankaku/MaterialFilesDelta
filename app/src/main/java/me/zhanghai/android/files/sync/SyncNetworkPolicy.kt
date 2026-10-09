/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import java.net.URI

internal object SyncNetworkPolicy {
    fun deferredBeforeStart(record: SyncRecord): SyncRecord =
        if (record.status in setOf(SyncStatus.PAUSED, SyncStatus.CONFLICT, SyncStatus.DELETION_REVIEW)) record
        else record.copy(status = SyncStatus.IDLE, detail = "mobile_data")

    fun canDeferResult(result: SyncRunResult): Boolean = result.status != SyncStatus.COMPLETE &&
        result.detail !in setOf("recovery_required", "plan_changed")

    fun usesRemoteStorage(task: SyncTask): Boolean = listOf(task.leftUri, task.rightUri).any {
        URI(it).scheme?.lowercase() in setOf("sftp", "dav", "davs")
    }

    fun blocked(context: Context, task: SyncTask, enabled: Boolean): Boolean {
        if (!task.isMobileTwoWayBlocked(enabled) || task.mode != SyncMode.TWO_WAY || !usesRemoteStorage(task)) return false
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = manager.activeNetwork?.let(manager::getNetworkCapabilities)
        return mobileNetwork(capabilities, manager.isActiveNetworkMetered)
    }

    internal fun mobileNetwork(capabilities: NetworkCapabilities?, metered: Boolean): Boolean =
        capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true ||
            ((capabilities == null || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) && metered)

    fun watch(context: Context, changed: () -> Unit): AutoCloseable {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = changed()
            override fun onLost(network: Network) = changed()
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = changed()
        }
        if (Build.VERSION.SDK_INT >= 24) manager.registerDefaultNetworkCallback(callback)
        else manager.registerNetworkCallback(NetworkRequest.Builder().clearCapabilities().build(), callback)
        return AutoCloseable { manager.unregisterNetworkCallback(callback) }
    }
}
