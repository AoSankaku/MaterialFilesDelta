/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SyncNetworkPolicyTest {
    private val remote = SyncTask("task", "Photos", "file:///left", "davs://user@host/right", SyncMode.TWO_WAY)

    @Test fun mobileTwoWayIsBlockedButOneWayLocalAndOptOutAreAllowed() {
        val context = mock(Context::class.java)
        val manager = mock(ConnectivityManager::class.java)
        val network = mock(Network::class.java)
        `when`(context.getSystemService(ConnectivityManager::class.java)).thenReturn(manager)
        `when`(manager.activeNetwork).thenReturn(network)
        val cellular = capabilities(NetworkCapabilities.TRANSPORT_CELLULAR)
        `when`(manager.getNetworkCapabilities(network)).thenReturn(cellular)
        assertTrue(SyncNetworkPolicy.blocked(context, remote, true))
        assertFalse(SyncNetworkPolicy.blocked(context,
            remote.copy(blockMobileTwoWayOverride = false), true))
        assertTrue(SyncNetworkPolicy.blocked(context,
            remote.copy(blockMobileTwoWayOverride = true), false))
        assertFalse(SyncNetworkPolicy.blocked(context, remote.copy(mode = SyncMode.ONE_WAY), true))
        assertFalse(SyncNetworkPolicy.blocked(context,
            remote.copy(mode = SyncMode.ONE_WAY, blockMobileTwoWayOverride = true), false))
        assertFalse(SyncNetworkPolicy.blocked(context, remote.copy(rightUri = "content://folders/right"), true))
        assertFalse(SyncNetworkPolicy.blocked(context, remote, false))
    }

    @Test fun meteredWifiIsAllowedAndCellularVpnIsBlocked() {
        assertFalse(SyncNetworkPolicy.mobileNetwork(capabilities(NetworkCapabilities.TRANSPORT_WIFI), true))
        assertFalse(SyncNetworkPolicy.mobileNetwork(capabilities(NetworkCapabilities.TRANSPORT_ETHERNET), false))
        assertTrue(SyncNetworkPolicy.mobileNetwork(capabilities(NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.TRANSPORT_CELLULAR), false))
        assertTrue(SyncNetworkPolicy.mobileNetwork(capabilities(NetworkCapabilities.TRANSPORT_VPN), true))
        assertFalse(SyncNetworkPolicy.mobileNetwork(capabilities(NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.TRANSPORT_WIFI), false))
        assertTrue(SyncNetworkPolicy.mobileNetwork(null, true))
    }

    @Test fun davSftpAndNextcloudUrisAreRecognizedWithoutOpeningStorage() {
        for (scheme in listOf("dav", "davs", "sftp")) {
            assertTrue(SyncNetworkPolicy.usesRemoteStorage(remote.copy(rightUri = "$scheme://user@host/right")))
        }
        assertFalse(SyncNetworkPolicy.usesRemoteStorage(remote.copy(rightUri = "file:///right")))
    }

    @Test fun blockedStartPreservesRecoveryAndReviewStates() {
        for (record in listOf(
            SyncRecord(remote, status = SyncStatus.PAUSED, detail = "recovery_required"),
            SyncRecord(remote, status = SyncStatus.PAUSED, detail = "plan_changed"),
            SyncRecord(remote, status = SyncStatus.DELETION_REVIEW, pendingDeletes = listOf("RIGHT: keep.txt"),
                pendingPlanFingerprint = "reviewed-plan"),
            SyncRecord(remote, status = SyncStatus.CONFLICT, conflicts = listOf("keep.txt"))
        )) assertEquals(record, SyncNetworkPolicy.deferredBeforeStart(record))
        assertEquals("mobile_data", SyncNetworkPolicy.deferredBeforeStart(SyncRecord(remote)).detail)
    }

    @Test fun networkCancellationInProgressCallbackDefersButRecoveryAndChangedPlanStayPaused() {
        val plan = SyncPlan(emptyList(), emptyList(), false, "")
        assertTrue(SyncNetworkPolicy.canDeferResult(SyncRunResult(SyncStatus.ERROR, emptyMap(), plan, "callback_error")))
        for (detail in listOf("recovery_required", "plan_changed")) {
            assertFalse(SyncNetworkPolicy.canDeferResult(SyncRunResult(SyncStatus.PAUSED, emptyMap(), plan, detail)))
        }
        assertFalse(SyncNetworkPolicy.canDeferResult(SyncRunResult(SyncStatus.COMPLETE, emptyMap(), plan)))
    }

    private fun capabilities(vararg transports: Int) = mock(NetworkCapabilities::class.java).apply {
        transports.forEach { `when`(hasTransport(it)).thenReturn(true) }
    }
}
