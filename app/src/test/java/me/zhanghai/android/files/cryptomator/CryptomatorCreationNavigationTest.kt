package me.zhanghai.android.files.cryptomator

import android.app.Activity
import android.app.Application
import android.content.Intent
import java8.nio.file.Paths
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import me.zhanghai.android.files.util.extraPath
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class CryptomatorCreationNavigationTest {
    @Before fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test fun successReturnsToTheCallerWithoutStartingAnotherFileList() {
        // Exercise only the completion path, without filesystem access or a crypto worker.
        val activity = Robolectric.buildActivity(CryptomatorCreateActivity::class.java).get()
        val vault = Paths.get("/storage/emulated/0/Documents/NewVault")
        activity.finishWithCreatedVault(vault)
        assertTrue(activity.isFinishing)
        val shadow = shadowOf(activity)
        assertEquals(Activity.RESULT_OK, shadow.resultCode)
        assertEquals(vault, shadow.resultIntent.extraPath)
        assertEquals(1, shadow.resultIntent.extras!!.size())
        assertNull(shadow.nextStartedActivity)
    }

    @Test fun theResultContractAcceptsOnlySuccessfulLocalVaultPaths() {
        val contract = CryptomatorCreateActivity.Contract()
        val vault = Paths.get("/storage/emulated/0/Documents/NewVault")
        val result = Intent().apply { extraPath = vault }
        assertEquals(vault, contract.parseResult(Activity.RESULT_OK, result))
        assertNull(contract.parseResult(Activity.RESULT_CANCELED, result))
        assertNull(contract.parseResult(Activity.RESULT_OK, null))
        assertNull(contract.parseResult(Activity.RESULT_OK, Intent()))
        assertNull(contract.parseResult(Activity.RESULT_OK, Intent().apply {
            extraPath = Paths.get("/archive.zip").createArchiveRootPath()
        }))
    }

    @Test fun theContractKeepsBothCreationAndConversionRequests() {
        val context = RuntimeEnvironment.getApplication()
        val parent = Paths.get("/storage/emulated/0/Documents")
        val contract = CryptomatorCreateActivity.Contract()
        for (request in listOf(CryptomatorCreateActivity.createIntent(context, parent),
            CryptomatorCreateActivity.encryptIntent(context, parent.resolve("Folder")))) {
            val launched = contract.createIntent(context, request)
            assertSame(request, launched)
            assertEquals(CryptomatorCreateActivity::class.java.name, launched.component!!.className)
            assertEquals(0, launched.flags and (Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
