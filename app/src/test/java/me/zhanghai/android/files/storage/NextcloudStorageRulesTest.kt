/*
 * Copyright (c) 2026 Material Files contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.storage

import me.zhanghai.android.files.provider.webdav.client.Authority
import me.zhanghai.android.files.provider.webdav.client.AccessTokenAuthentication
import me.zhanghai.android.files.provider.webdav.client.PasswordAuthentication
import me.zhanghai.android.files.provider.webdav.client.Protocol
import org.junit.Assert.assertThrows
import org.junit.Assert.assertSame
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NextcloudStorageRulesTest {
    @Test
    fun rejectsWebDavThenNextcloudAndNextcloudThenWebDav() {
        val webDav = webDavServer(1L)
        val nextcloud = nextcloudServer(2L)

        assertThrows(DuplicateWebDavStorageException::class.java) {
            ensureNoDuplicateWebDavAccount(nextcloud, listOf(webDav))
        }
        assertThrows(DuplicateWebDavStorageException::class.java) {
            ensureNoDuplicateWebDavAccount(webDav.copyWithId(3L), listOf(nextcloud))
        }
    }

    @Test
    fun continuesToAllowMultipleOrdinaryWebDavEntries() {
        val first = webDavServer(1L)
        val second = webDavServer(2L)
        val third = webDavServer(3L)

        ensureNoDuplicateWebDavAccount(third, listOf(first, second))
        assertSame(first, findStoredWebDavServer(authority, listOf(first, second)))
    }

    @Test
    fun authenticationLookupSelectsNextcloudAndRejectsMixedAmbiguity() {
        val nextcloud = nextcloudServer(2L)
        assertSame(nextcloud, findStoredWebDavServer(authority, listOf(nextcloud)))
        assertThrows(DuplicateWebDavStorageException::class.java) {
            findStoredWebDavServer(authority, listOf(nextcloud, webDavServer(3L)))
        }
    }

    @Test
    fun authenticationToStringRedactsSecrets() {
        assertFalse(PasswordAuthentication("plain-password").toString().contains("plain-password"))
        assertFalse(AccessTokenAuthentication("plain-token").toString().contains("plain-token"))
    }

    private fun webDavServer(id: Long) = WebDavServer(
        id, null, authority, PasswordAuthentication("password"), ""
    )

    private fun nextcloudServer(id: Long) = NextcloudServer(
        id, null, "https://cloud.example", "alice", "alice_uid", "ciphertext", "iv"
    )

    private fun WebDavServer.copyWithId(id: Long) = WebDavServer(
        id, customName, authority, authentication, relativePath
    )

    companion object {
        private val authority = Authority(Protocol.DAVS, "cloud.example", 443, "alice")
    }
}
