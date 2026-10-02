package me.zhanghai.android.files.cryptomator

import java8.nio.file.FileSystem
import java8.nio.file.LinkOption
import java8.nio.file.NoSuchFileException
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.spi.FileSystemProvider
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*

class CryptomatorVaultTest {
    private val provider = mock(FileSystemProvider::class.java)
    private val fileSystem = mock(FileSystem::class.java).also {
        `when`(it.provider()).thenReturn(provider)
    }
    private val root = path()
    private val vaultConfig = path()
    private val masterkey = path()

    init {
        `when`(root.resolve("vault.cryptomator")).thenReturn(vaultConfig)
        `when`(root.resolve("masterkey.cryptomator")).thenReturn(masterkey)
        attributes(root, directory = true)
        missing(vaultConfig)
        missing(masterkey)
    }

    @Test fun normalDirectoryIsNotAVault() {
        assertFalse(CryptomatorVault.isVaultRoot(root))
    }

    @Test fun configRoutesToVaultBeforeAuthentication() {
        attributes(vaultConfig, regular = true)
        assertTrue(CryptomatorVault.isVaultRoot(root))
        verify(provider).readAttributes(root, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        verify(provider).readAttributes(vaultConfig, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    }

    @Test fun legacyOrIncompleteVaultIsRoutedForSafeRejection() {
        attributes(masterkey, regular = true)
        assertTrue(CryptomatorVault.isVaultRoot(root))
    }

    @Test fun markerDirectoryDoesNotMisclassifyOrdinaryFolder() {
        attributes(vaultConfig, directory = true)
        assertFalse(CryptomatorVault.isVaultRoot(root))
    }

    @Test fun symbolicRootAndMarkerAreNeverFollowed() {
        attributes(vaultConfig, symbolic = true)
        assertFalse(CryptomatorVault.isVaultRoot(root))
        attributes(vaultConfig, regular = true)
        attributes(root, directory = true, symbolic = true)
        assertFalse(CryptomatorVault.isVaultRoot(root))
    }

    @Test fun ciphertextSubpathResolvesToContainingVault() {
        attributes(vaultConfig, regular = true)
        val child = path()
        val deeper = path()
        `when`(deeper.parent).thenReturn(child)
        `when`(child.parent).thenReturn(root)
        missing(child)
        missing(deeper)
        assertSame(root, CryptomatorVault.findContainingVault(deeper))
    }

    @Test fun symbolicVaultRootRoutesToActualRoot() {
        attributes(vaultConfig, regular = true)
        val alias = path()
        attributes(alias, symbolic = true)
        `when`(alias.toRealPath()).thenReturn(root)
        assertTrue(CryptomatorVault.isVaultRoot(alias))
        assertSame(root, CryptomatorVault.findContainingVault(alias))
    }

    @Test fun aliasToCiphertextDescendantCannotBypassVaultRouting() {
        attributes(vaultConfig, regular = true)
        val ciphertextDirectory = path()
        missing(ciphertextDirectory)
        `when`(ciphertextDirectory.parent).thenReturn(root)
        val alias = path()
        `when`(alias.toRealPath()).thenReturn(ciphertextDirectory)
        assertSame(root, CryptomatorVault.findContainingVault(alias))
    }

    @Test fun missingRootDoesNotCrashListing() {
        missing(root)
        assertFalse(CryptomatorVault.isVaultRoot(root))
        assertNull(CryptomatorVault.findContainingVault(root))
    }

    private fun path(): Path = mock(Path::class.java).also {
        `when`(it.fileSystem).thenReturn(fileSystem)
        `when`(it.toRealPath()).thenReturn(it)
    }

    private fun attributes(path: Path, directory: Boolean = false, regular: Boolean = false,
                           symbolic: Boolean = false) {
        val attrs = mock(BasicFileAttributes::class.java)
        `when`(attrs.isDirectory).thenReturn(directory)
        `when`(attrs.isRegularFile).thenReturn(regular)
        `when`(attrs.isSymbolicLink).thenReturn(symbolic)
        doReturn(attrs).`when`(provider).readAttributes(
            path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
        )
    }

    private fun missing(path: Path) {
        doThrow(NoSuchFileException("missing")).`when`(provider).readAttributes(
            path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
        )
    }
}
