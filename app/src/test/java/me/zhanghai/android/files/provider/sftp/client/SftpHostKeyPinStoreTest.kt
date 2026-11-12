/*
 * Copyright (c) 2026 Material Files contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.sftp.client

import java.io.File
import java.io.IOException
import java.security.KeyPair
import java.security.KeyPairGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SftpHostKeyPinStoreTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test
    fun unknownKeyFailsUntilExplicitlyPinnedAndPinSurvivesStoreRecreation() {
        val key = newKeyPair()
        val firstStore = SftpHostKeyPinStore(temporaryFolder.root)
        val expectedFingerprint = SftpHostKeyPinStore.formatFingerprint(
            SftpHostKeyPinStore.keyDigest(key.public)
        )

        assertEquals(
            SftpHostKeyPinStore.Verification.Unknown(expectedFingerprint),
            firstStore.verify("sftp.example.com", 22, key.public)
        )

        firstStore.pinIfAbsent("sftp.example.com", 22, expectedFingerprint)

        val reloadedStore = SftpHostKeyPinStore(temporaryFolder.root)
        assertEquals(
            SftpHostKeyPinStore.Verification.Trusted,
            reloadedStore.verify("sftp.example.com", 22, key.public)
        )
    }

    @Test
    fun changedKeyIsRejectedAndCannotReplaceAnExistingPin() {
        val pinnedKey = newKeyPair()
        val changedKey = newKeyPair()
        val store = SftpHostKeyPinStore(temporaryFolder.root)
        val pinnedFingerprint = fingerprint(pinnedKey)
        val changedFingerprint = fingerprint(changedKey)
        store.pinIfAbsent("sftp.example.com", 22, pinnedFingerprint)

        assertEquals(
            SftpHostKeyPinStore.Verification.Mismatch(
                pinnedFingerprint, changedFingerprint
            ),
            store.verify("sftp.example.com", 22, changedKey.public)
        )
        assertThrows(IOException::class.java) {
            store.pinIfAbsent("sftp.example.com", 22, changedFingerprint)
        }
        assertEquals(
            SftpHostKeyPinStore.Verification.Trusted,
            store.verify("sftp.example.com", 22, pinnedKey.public)
        )
    }

    @Test
    fun sshjVerifierRejectsUnknownAndChangedKeys() {
        val key = newKeyPair()
        val changedKey = newKeyPair()
        val store = SftpHostKeyPinStore(temporaryFolder.root)
        val verifier = SftpPinnedHostKeyVerifier(Authority("sftp.example.com", 22, "user"), store)

        assertFalse(verifier.verify("sftp.example.com", 22, key.public))
        assertTrue(verifier.rejection is UnknownSftpHostKeyException)

        store.pinIfAbsent("sftp.example.com", 22, fingerprint(key))
        assertTrue(verifier.verify("sftp.example.com", 22, key.public))
        assertTrue(verifier.verify("192.0.2.1", 22, key.public))
        assertFalse(verifier.verify("sftp.example.com", 22, changedKey.public))
        assertTrue(verifier.rejection is ChangedSftpHostKeyException)
    }

    @Test
    fun pinsAreScopedToCanonicalHostAndPort() {
        val key = newKeyPair()
        val store = SftpHostKeyPinStore(temporaryFolder.root)
        store.pinIfAbsent("SFTP.Example.COM.", 22, fingerprint(key))

        assertEquals(
            SftpHostKeyPinStore.Verification.Trusted,
            store.verify("sftp.example.com", 22, key.public)
        )
        assertEquals(
            SftpHostKeyPinStore.Verification.Unknown(fingerprint(key)),
            store.verify("sftp.example.com", 2222, key.public)
        )
    }

    @Test
    fun corruptPinStoreFailsClosed() {
        File(temporaryFolder.root, "sftp-host-key-pins").writeBytes(byteArrayOf(1, 2, 3))
        val store = SftpHostKeyPinStore(temporaryFolder.root)

        assertThrows(IOException::class.java) {
            store.verify("sftp.example.com", 22, newKeyPair().public)
        }
    }

    private fun fingerprint(keyPair: KeyPair): String =
        SftpHostKeyPinStore.formatFingerprint(SftpHostKeyPinStore.keyDigest(keyPair.public))

    private fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("RSA").run {
        initialize(1024)
        generateKeyPair()
    }
}
