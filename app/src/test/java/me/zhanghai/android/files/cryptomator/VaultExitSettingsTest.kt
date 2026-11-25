package me.zhanghai.android.files.cryptomator

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [28])
class VaultExitSettingsTest {
    @Test
    fun remembersAnOpaqueFolderChoiceAndCanReplaceItWithAGlobalChoice() {
        val context = RuntimeEnvironment.getApplication()
        val root = "shared-storage:primary:private-vault"
        val folder = listOf(root, "/secret-child.sec")
        val otherFolder = listOf(root, "/other-child.sec")
        val settings = VaultExitSettings(context)
        val initial = settings.read()
        assertNull(initial.action(folder))

        initial.remember(folder, VaultExitAction.KEEP_UNLOCKED, forAll = false)
        settings.save(initial)
        val local = VaultExitSettings(context).read()
        assertEquals(VaultExitAction.KEEP_UNLOCKED, local.action(folder))
        assertNull(local.action(otherFolder))
        val persisted = File(context.noBackupFilesDir, "vault-exit.json").readText()
        assertFalse(persisted.contains("private-vault"))
        assertFalse(persisted.contains("secret-child.sec"))

        local.remember(otherFolder, VaultExitAction.LOCK, forAll = true)
        settings.save(local)
        val global = settings.read()
        assertEquals(VaultExitAction.LOCK, global.action(folder))
        assertEquals(VaultExitAction.LOCK, global.action(listOf("another-volume")))

        settings.reset()
        assertNull(settings.read().action(folder))
    }
}
