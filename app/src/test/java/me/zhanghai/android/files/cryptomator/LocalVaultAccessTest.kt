package me.zhanghai.android.files.cryptomator

import android.content.Context
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class LocalVaultAccessTest {
    private val expected = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FVault")

    @Test fun primaryAndRemovableVaultPathsMapExactly() {
        assertEquals("primary:Documents/Vault", LocalVaultAccess.documentIdForPath("/storage/emulated/0/Documents/Vault", 0))
        assertEquals("ABCD-1234:Vault", LocalVaultAccess.documentIdForPath("/storage/ABCD-1234/Vault", 0))
    }

    @Test fun privateAndOtherUserPathsCannotSelectAnUnrelatedPrimaryVault() {
        assertThrows(IOException::class.java) { LocalVaultAccess.documentIdForPath("/data/user/0/app/Vault", 0) }
        assertThrows(IOException::class.java) { LocalVaultAccess.documentIdForPath("/storage/emulated/10/Documents/Vault", 0) }
    }

    @Test fun selectedParentSiblingAndDifferentProviderAreRejected() {
        assertFalse(LocalVaultAccess.matches(Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADocuments"), expected))
        assertFalse(LocalVaultAccess.matches(Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FOther"), expected))
        assertFalse(LocalVaultAccess.matches(Uri.parse("content://other.provider/tree/primary%3ADocuments%2FVault"), expected))
        assertFalse(LocalVaultAccess.matches(Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FVault/document/primary%3ADocuments%2FVault%2Fd"), expected))
        assertTrue(LocalVaultAccess.matches(expected, expected))
    }

    @Test fun rejectedSelectionNeverPersistsPermission() {
        val resolver = mock(ContentResolver::class.java)
        val context = mock(Context::class.java)
        `when`(context.contentResolver).thenReturn(resolver)
        val wrongFolder = Intent().setData(Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADocuments"))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        assertThrows(IOException::class.java) { LocalVaultAccess.acceptGrant(context, expected, wrongFolder) }
        verifyNoInteractions(resolver)
    }

    @Test fun readOnlyGrantIsRejectedAndExactReadWriteGrantIsRetained() {
        val resolver = mock(ContentResolver::class.java)
        val context = mock(Context::class.java)
        `when`(context.contentResolver).thenReturn(resolver)
        val result = Intent().setData(expected).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertThrows(IOException::class.java) { LocalVaultAccess.acceptGrant(context, expected, result) }
        verifyNoInteractions(resolver)
        result.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        assertEquals(expected, LocalVaultAccess.acceptGrant(context, expected, result))
        verify(resolver).takePersistableUriPermission(expected,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }
}
