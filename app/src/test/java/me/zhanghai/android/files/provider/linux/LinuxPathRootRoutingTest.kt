/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.linux

import android.app.Application
import android.os.Build
import java.io.File
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.remote.RemoteFileSystemException
import me.zhanghai.android.files.provider.root.RootStrategy
import me.zhanghai.android.files.provider.root.callRootable
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.valueCompat
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [23, 35])
class LinuxPathRootRoutingTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var previousStrategy: RootStrategy

    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, context)
        shadowOf(context).grantPermissions(
            "me.zhanghai.android.files.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        )
        previousStrategy = Settings.ROOT_STRATEGY.valueCompat
        Settings.ROOT_STRATEGY.putValue(RootStrategy.AUTOMATIC)
    }

    @After
    fun tearDown() {
        Settings.ROOT_STRATEGY.putValue(previousStrategy)
    }

    @Test
    fun appOwnedDataRootsUseLocalRoutingForStreamsAndAttributes() {
        val credentialRoot = credentialRoot()
        assertLocal(File(credentialRoot, "cache/viewer/image.jpg"), isAttributeAccess = false)
        assertLocal(File(credentialRoot, "cache/viewer/image.jpg"), isAttributeAccess = true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val deviceProtectedRoot = context.createDeviceProtectedStorageContext().dataDir
            assertLocal(File(deviceProtectedRoot, "cache/viewer/image.jpg"), isAttributeAccess = false)
            assertLocal(File(deviceProtectedRoot, "cache/viewer/image.jpg"), isAttributeAccess = true)
        }

        val legacyAlias = File("/data/data/${context.packageName}")
        if (runCatching { legacyAlias.canonicalFile == credentialRoot.canonicalFile }.getOrDefault(false)) {
            assertLocal(File(legacyAlias, "cache/viewer/image.jpg"), isAttributeAccess = false)
        }
    }

    @Test
    fun siblingEscapesAndSystemPathsStillUseRootInAutomaticMode() {
        val credentialRoot = credentialRoot()
        val sibling = File(credentialRoot.parentFile, "${context.packageName}.other/cache/image.jpg")
        assertRoot(sibling, isAttributeAccess = false)

        val escaped = File(credentialRoot, "../${context.packageName}.other/cache/image.jpg")
        assertRoot(escaped, isAttributeAccess = true)
        assertRoot(File("/system/bin/sh"), isAttributeAccess = false)
    }

    @Test
    fun explicitAlwaysAndNeverStrategiesKeepTheirExistingRouting() {
        val cacheImage = File(context.cacheDir, "viewer/image.jpg")
        Settings.ROOT_STRATEGY.putValue(RootStrategy.ALWAYS)
        assertRoot(cacheImage, isAttributeAccess = false)

        Settings.ROOT_STRATEGY.putValue(RootStrategy.NEVER)
        assertLocal(cacheImage, isAttributeAccess = false)
    }

    private fun assertLocal(file: File, isAttributeAccess: Boolean) {
        assertEquals("local", route(file, isAttributeAccess))
    }

    private fun credentialRoot(): File = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        context.dataDir
    } else {
        File(context.applicationInfo.dataDir)
    }

    private fun assertRoot(file: File, isAttributeAccess: Boolean) {
        try {
            route(file, isAttributeAccess)
            throw AssertionError("Expected root routing for $file")
        } catch (exception: RemoteFileSystemException) {
            // The root probe throws this exact exception when selected.
            assertEquals("Root provider was selected", exception.message)
        }
    }

    private fun route(file: File, isAttributeAccess: Boolean): String {
        val path = LinuxFileSystemProvider.fileSystem.getPath(file.absolutePath)
        return callRootable(path, isAttributeAccess, RouteProbe(isRoot = false), RouteProbe(isRoot = true)) {
            invoke()
        }
    }

    private data class RouteProbe(val isRoot: Boolean) {
        fun invoke(): String {
            if (isRoot) throw RemoteFileSystemException("Root provider was selected")
            return "local"
        }
    }
}
