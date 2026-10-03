package me.zhanghai.android.files.cryptomator

import android.app.Application
import android.net.Uri
import java8.nio.file.FileSystem
import java8.nio.file.Path
import me.zhanghai.android.files.provider.document.DocumentFileSystem
import me.zhanghai.android.files.provider.document.DocumentFileSystemProvider
import org.junit.runner.RunWith
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class RawVaultBrowseScopeTest {
    private val fileSystem = mock(FileSystem::class.java)

    @Test
    fun allowsOnlyCanonicalPathsBelowConfirmedRootEvenAfterMarkerChanges() {
        val root = path()
        val child = path()
        val sibling = path()
        `when`(root.toRealPath()).thenReturn(root)
        `when`(child.toRealPath()).thenReturn(child)
        `when`(child.startsWith(root)).thenReturn(true)
        `when`(sibling.toRealPath()).thenReturn(sibling)
        `when`(sibling.startsWith(root)).thenReturn(false)

        val scope = checkNotNull(RawVaultBrowseScope.create(root))

        assertTrue(scope.allows(root))
        assertTrue(scope.allows(child))
        assertFalse(scope.allows(sibling))
    }

    @Test
    fun canonicalPathRejectsDotDotAndSymlinkEscapesAndOtherFilesystems() {
        val root = path()
        val traversalPath = path()
        val symlinkPath = path()
        val outsideTarget = path()
        val otherFileSystemPath = path(mock(FileSystem::class.java))
        `when`(root.toRealPath()).thenReturn(root)
        `when`(traversalPath.toRealPath()).thenReturn(outsideTarget)
        `when`(symlinkPath.toRealPath()).thenReturn(outsideTarget)
        `when`(outsideTarget.startsWith(root)).thenReturn(false)

        val scope = checkNotNull(RawVaultBrowseScope.create(root))

        assertFalse(scope.allows(traversalPath))
        assertFalse(scope.allows(symlinkPath))
        assertFalse(scope.allows(otherFileSystemPath))
    }

    @Test
    fun symlinkEscapeIsDeniedForBrowsingButItsVaultEntryStillWarns() {
        val root = path()
        val symlinkEntry = path()
        val fileName = path()
        val outsideTarget = path()
        `when`(root.toRealPath()).thenReturn(root)
        `when`(symlinkEntry.toRealPath()).thenReturn(outsideTarget)
        `when`(symlinkEntry.parent).thenReturn(root)
        `when`(symlinkEntry.fileName).thenReturn(fileName)
        `when`(root.resolve(fileName)).thenReturn(symlinkEntry)
        `when`(symlinkEntry.startsWith(root)).thenReturn(true)
        `when`(outsideTarget.startsWith(root)).thenReturn(false)

        val scope = checkNotNull(RawVaultBrowseScope.create(root))

        assertFalse(scope.allows(symlinkEntry))
        assertTrue(scope.allowsForWarning(symlinkEntry))
    }

    @Test
    fun documentProviderScopeUsesNormalizedTreePathAncestry() {
        val documentFileSystem = DocumentFileSystem(
            DocumentFileSystemProvider, Uri.parse("content://example/tree/root")
        )
        val root = documentFileSystem.getPath("/vault")
        val child = documentFileSystem.getPath("/vault/ciphertext")
        val escape = documentFileSystem.getPath("/vault/../sibling")
        val scope = checkNotNull(RawVaultBrowseScope.create(root))

        assertTrue(scope.allows(child))
        assertFalse(scope.allows(escape))
    }

    @Test
    fun nestedScopeRestoresOuterGrantUntilNavigationLeavesIt() {
        val outerRoot = path()
        val nestedRoot = path()
        val outerChild = path()
        val outside = path()
        `when`(outerRoot.toRealPath()).thenReturn(outerRoot)
        `when`(nestedRoot.toRealPath()).thenReturn(nestedRoot)
        `when`(nestedRoot.startsWith(outerRoot)).thenReturn(true)
        `when`(outerChild.toRealPath()).thenReturn(outerChild)
        `when`(outerChild.startsWith(outerRoot)).thenReturn(true)
        `when`(outside.toRealPath()).thenReturn(outside)
        `when`(outside.startsWith(outerRoot)).thenReturn(false)
        val stack = RawVaultBrowseScopeStack()
        val outerScope = checkNotNull(RawVaultBrowseScope.create(outerRoot))
        val nestedScope = checkNotNull(RawVaultBrowseScope.create(nestedRoot))

        assertTrue(stack.push(outerScope))
        assertTrue(stack.push(nestedScope))
        assertTrue(stack.active === nestedScope)
        assertTrue(stack.outermost === outerScope)
        assertTrue(RawVaultWarningRegistry.contains(outerChild))

        stack.retainScopesContaining(outerChild)
        assertTrue(stack.active === outerScope)
        assertTrue(RawVaultWarningRegistry.contains(outerChild))

        stack.retainScopesContaining(outside)
        assertTrue(stack.active == null)
        assertFalse(RawVaultWarningRegistry.contains(outerChild))
    }

    private fun path(fs: FileSystem = fileSystem): Path = mock(Path::class.java).also {
        `when`(it.fileSystem).thenReturn(fs)
    }
}
