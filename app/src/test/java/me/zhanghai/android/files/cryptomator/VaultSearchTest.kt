package me.zhanghai.android.files.cryptomator

import java8.nio.file.DirectoryStream
import java8.nio.file.FileSystem
import java8.nio.file.NoSuchFileException
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.spi.FileSystemProvider
import me.zhanghai.android.files.provider.common.WalkFileTreeSearchable
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*

/** Exercises the provider calls made by the real breadth-first search traversal. */
class VaultSearchTest {
    private val attributes = mutableMapOf<Path, BasicFileAttributes>()
    private val children = mutableMapOf<Path, List<Path>>()
    private val opened = mutableListOf<Path>()
    private val provider = mock(FileSystemProvider::class.java) { call ->
        when (call.method.name) {
            "readAttributes" -> attributes[call.arguments[0]] ?: throw NoSuchFileException("missing")
            "newDirectoryStream" -> {
                val path = call.arguments[0] as Path
                opened.add(path)
                object : DirectoryStream<Path> {
                    override fun iterator(): MutableIterator<Path> = (children[path] ?: emptyList()).toMutableList().iterator()
                    override fun close() { }
                }
            }
            else -> RETURNS_DEFAULTS.answer(call)
        }
    }
    private val fileSystem = mock(FileSystem::class.java).also {
        `when`(it.provider()).thenReturn(provider)
    }

    @Test fun searchingParentIncludesVaultButNeverItsCiphertextChildren() {
        val parent = path("parent", true)
        val vault = path("match-vault", true)
        val marker = path("vault.cryptomator", false)
        val ciphertext = path("match.c9r", false)
        val ordinary = path("match.txt", false)
        `when`(vault.resolve("vault.cryptomator")).thenReturn(marker)
        children[parent] = listOf(vault, ordinary)
        children[vault] = listOf(marker, ciphertext)
        val found = mutableListOf<Path>()
        WalkFileTreeSearchable.search(parent, "match", 0) { found.addAll(it) }
        assertEquals(listOf(vault, ordinary), found)
        assertEquals(listOf(parent), opened)
    }

    @Test fun searchingVaultRootDoesNotOpenItsDirectoryStream() {
        val vault = path("vault", true)
        val marker = path("vault.cryptomator", false)
        `when`(vault.resolve("vault.cryptomator")).thenReturn(marker)
        children[vault] = listOf(marker)
        val found = mutableListOf<Path>()
        WalkFileTreeSearchable.search(vault, "cryptomator", 0) { found.addAll(it) }
        assertTrue(found.isEmpty())
        assertTrue(opened.isEmpty())
    }

    @Test fun aliasToCiphertextDescendantIsNotSearchedOrPublished() {
        val parent = path("parent", true)
        val vault = path("vault", true)
        val marker = path("vault.cryptomator", false)
        val data = path("d", true)
        val alias = path("match-alias", true)
        val ciphertext = path("match.c9r", false)
        `when`(vault.resolve("vault.cryptomator")).thenReturn(marker)
        `when`(data.parent).thenReturn(vault)
        `when`(alias.toRealPath()).thenReturn(data)
        children[parent] = listOf(alias)
        children[alias] = listOf(ciphertext)
        val found = mutableListOf<Path>()
        WalkFileTreeSearchable.search(parent, "match", 0) { found.addAll(it) }
        assertTrue(found.isEmpty())
        assertEquals(listOf(parent), opened)
    }

    @Test fun aliasToCiphertextFileIsNotPublished() {
        val parent = path("parent", true)
        val vault = path("vault", true)
        val marker = path("vault.cryptomator", false)
        val ciphertext = path("cipher.c9r", false)
        val alias = path("match-alias.txt", false)
        `when`(vault.resolve("vault.cryptomator")).thenReturn(marker)
        `when`(ciphertext.parent).thenReturn(vault)
        `when`(alias.toRealPath()).thenReturn(ciphertext)
        children[parent] = listOf(alias)
        val found = mutableListOf<Path>()
        WalkFileTreeSearchable.search(parent, "match", 0) { found.addAll(it) }
        assertTrue(found.isEmpty())
        assertEquals(listOf(parent), opened)
    }

    @Test fun ordinaryNestedFoldersAreStillSearched() {
        val parent = path("parent", true)
        val folder = path("ordinary", true)
        val file = path("match.txt", false)
        children[parent] = listOf(folder)
        children[folder] = listOf(file)
        val found = mutableListOf<Path>()
        WalkFileTreeSearchable.search(parent, "match", 0) { found.addAll(it) }
        assertEquals(listOf(file), found)
        assertTrue(opened.contains(folder))
    }

    @Test fun rawVaultSearchDoesNotFollowSymlinkOutsideConfirmedRoot() {
        val vault = path("vault", true)
        val alias = path("match-alias", true)
        val outside = path("outside", true)
        val outsideFile = path("match-outside.txt", false)
        `when`(alias.toRealPath()).thenReturn(outside)
        `when`(outside.startsWith(vault)).thenReturn(false)
        children[vault] = listOf(alias)
        children[alias] = listOf(outsideFile)
        val scope = checkNotNull(RawVaultBrowseScope.create(vault))
        val found = mutableListOf<Path>()

        WalkFileTreeSearchable.search(vault, "match", 0, scope) { found.addAll(it) }

        assertTrue(found.isEmpty())
        assertEquals(listOf(vault), opened)
    }

    private fun path(name: String, directory: Boolean): Path {
        val path = mock(Path::class.java)
        val filename = mock(Path::class.java)
        `when`(filename.toString()).thenReturn(name)
        `when`(path.fileName).thenReturn(filename)
        `when`(path.toString()).thenReturn(name)
        `when`(path.fileSystem).thenReturn(fileSystem)
        `when`(path.toRealPath()).thenReturn(path)
        val attrs = mock(BasicFileAttributes::class.java)
        `when`(attrs.isDirectory).thenReturn(directory)
        `when`(attrs.isRegularFile).thenReturn(!directory)
        `when`(attrs.fileKey()).thenReturn(name)
        attributes[path] = attrs
        // A missing marker path is intentionally absent from attributes.
        doAnswer { mock(Path::class.java).also { `when`(it.fileSystem).thenReturn(fileSystem) } }
            .`when`(path).resolve(anyString())
        return path
    }
}
