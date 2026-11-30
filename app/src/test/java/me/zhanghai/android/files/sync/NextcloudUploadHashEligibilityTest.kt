/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.webdav.WebDavFileSystemProvider
import me.zhanghai.android.files.provider.webdav.client.Authority
import me.zhanghai.android.files.provider.webdav.client.NoneAuthentication
import me.zhanghai.android.files.provider.webdav.client.Protocol
import me.zhanghai.android.files.storage.NextcloudServer
import me.zhanghai.android.files.storage.Storage
import me.zhanghai.android.files.storage.WebDavServer
import me.zhanghai.android.files.storage.isNextcloudPath
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class NextcloudUploadHashEligibilityTest {
    @Before fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test fun savedNextcloudAuthorityAndRootEnableHashRequest() {
        val server = NextcloudServer(
            null, null, "https://nextcloud.example/install", "account", "user-id", "encrypted", "iv"
        )
        val stage = server.path.resolve("folder").resolve(".stage")

        assertTrue(isNextcloudUploadHashEligible(stage, listOf(server)))
    }

    @Test fun nextcloudRootContainmentUsesPathSegments() {
        val server = NextcloudServer(
            null, null, "https://nextcloud.example", "account", "user", "encrypted", "iv"
        )
        val root = server.path
        val sibling = root.resolveSibling("user-sibling").resolve(".stage")

        assertFalse(isNextcloudUploadHashEligible(sibling, listOf(server)))
    }

    @Test fun webDavInstallationPrefixAndCanonicalRoutesAreRecognized() {
        val authority = Authority(Protocol.DAV, "dav.example", 8080, "account")
        val fileSystem = WebDavFileSystemProvider.getOrNewFileSystem(authority)
        val savedRoot = WebDavServer(
            null, null, authority, NoneAuthentication, "install/remote.php/dav/files/user-id"
        )
        val currentRoot = WebDavServer(
            null, null, authority, NoneAuthentication, "prefix/remote.php/webdav"
        )
        val genericRoot = WebDavServer(null, null, authority, NoneAuthentication, "left")
        val missingUser = WebDavServer(
            null, null, authority, NoneAuthentication, "remote.php/dav/files"
        )

        assertTrue(isNextcloudUploadHashEligible(
            fileSystem.getPath("/install/remote.php/dav/files/user-id/left/.stage"),
            listOf(genericRoot, savedRoot)
        ))
        assertTrue(isNextcloudUploadHashEligible(
            fileSystem.getPath("/prefix/remote.php/webdav/left/.stage"),
            listOf(currentRoot)
        ))
        assertFalse(isNextcloudUploadHashEligible(
            fileSystem.getPath("/remote.php/dav/files/.stage"), listOf(missingUser)
        ))
    }

    @Test fun normalizedSavedRootMustStillContainTheCanonicalDavRoute() {
        val authority = Authority(Protocol.DAV, "dav.example", 8080, "account")
        val fileSystem = WebDavFileSystemProvider.getOrNewFileSystem(authority)
        val routeRemovedByParentSegments = WebDavServer(
            null, null, authority, NoneAuthentication,
            "install/remote.php/dav/files/user/../../unrelated"
        )

        assertFalse(isNextcloudUploadHashEligible(
            fileSystem.getPath("/install/remote.php/dav/unrelated/.stage"),
            listOf(routeRemovedByParentSegments)
        ))
    }

    @Test fun selectedAccountUnderSavedDavAncestorEnablesNamesAndUploadHashes() {
        val authority = Authority(Protocol.DAV, "dav.example", 8080, "account")
        val fileSystem = WebDavFileSystemProvider.getOrNewFileSystem(authority)
        val savedRoot = WebDavServer(null, null, authority, NoneAuthentication, "install/remote.php/dav")
        val account = fileSystem.getPath("/install/remote.php/dav/files/user")

        assertTrue(isNextcloudPath(account, listOf(savedRoot)))
        assertTrue(isNextcloudUploadHashEligible(account.resolve(".stage"), listOf(savedRoot)))
        assertFalse(isNextcloudPath(fileSystem.getPath("/other/remote.php/dav/files/user"), listOf(savedRoot)))
        assertFalse(isNextcloudPath(fileSystem.getPath("/install/remote.php/dav/calendars/user"), listOf(savedRoot)))
    }

    @Test fun genericRootsAndDifferentAuthoritiesDoNotEnableHashRequest() {
        val authority = Authority(Protocol.DAV, "dav.example", 8080, "account")
        val otherAuthority = authority.copy(host = "dav.example.attacker.invalid")
        val fileSystem = WebDavFileSystemProvider.getOrNewFileSystem(authority)
        val genericRoot = WebDavServer(null, null, authority, NoneAuthentication, "left")
        val wrongHostRoot = WebDavServer(
            null, null, otherAuthority, NoneAuthentication, "remote.php/dav/files/user"
        )
        val genericStage = fileSystem.getPath("/left/.stage")
        val routeStage = fileSystem.getPath("/remote.php/dav/files/user/.stage")

        assertFalse(isNextcloudUploadHashEligible(genericStage, listOf(genericRoot)))
        assertFalse(isNextcloudUploadHashEligible(routeStage, listOf(wrongHostRoot)))
    }
}
