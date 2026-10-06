package me.zhanghai.android.files.filejob

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrashRawVaultWarningTest {
    @Test fun recordedVaultSensitivityStillRequiresConfirmationAfterMarkersDisappear() {
        var asked = false
        val allowed = DeleteFileJob(emptyList()).confirmRawVaultMutation(emptyList(), {
            asked = true
            false
        }, forceWarning = true)
        assertTrue(asked)
        assertFalse(allowed)
    }

    @Test fun recordedVaultSensitivityCanBeExplicitlyAuthorized() {
        var asked = false
        val allowed = DeleteFileJob(emptyList()).confirmRawVaultMutation(emptyList(), {
            asked = true
            true
        }, forceWarning = true)
        assertTrue(asked)
        assertTrue(allowed)
    }
}
