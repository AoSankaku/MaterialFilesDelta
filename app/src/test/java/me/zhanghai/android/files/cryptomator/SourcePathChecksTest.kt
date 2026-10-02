package me.zhanghai.android.files.cryptomator

import java.io.IOException
import java8.nio.file.FileSystem
import java8.nio.file.LinkOption
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.spi.FileSystemProvider
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.mockito.Mockito.*

class SourcePathChecksTest {
    private val provider = mock(FileSystemProvider::class.java)
    private val fs = mock(FileSystem::class.java).also { `when`(it.provider()).thenReturn(provider) }
    private val path = mock(Path::class.java).also {
        `when`(it.fileSystem).thenReturn(fs)
        `when`(it.toAbsolutePath()).thenReturn(it)
        `when`(it.normalize()).thenReturn(it)
        `when`(it.toRealPath()).thenReturn(it)
    }

    @Test fun acceptsRegularFilesAndDirectoriesWithExactMetadataPaths() {
        attributes(regular = true)
        SourcePathChecks.requireDocument(path, false)
        attributes(directory = true)
        SourcePathChecks.requireDocument(path, true)
        verify(provider, atLeastOnce()).readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    }

    @Test fun refusesSymlinksAndSpecialFilesBeforeOpeningContent() {
        attributes(regular = true, symbolic = true)
        rejected { SourcePathChecks.requireDocument(path, false) }
        attributes()
        rejected { SourcePathChecks.requireDocument(path, false) }
    }

    @Test fun refusesAncestorAliasesEvenWhenTheLeafIsARegularFile() {
        attributes(regular = true)
        `when`(path.toRealPath()).thenReturn(mock(Path::class.java))
        rejected { SourcePathChecks.requireDocument(path, false) }
    }

    @Test fun refusesProviderFileTypeMismatch() {
        attributes(directory = true)
        rejected { SourcePathChecks.requireDocument(path, false) }
        attributes(regular = true)
        rejected { SourcePathChecks.requireDocument(path, true) }
    }

    @Test fun cancellationRemainsInterruptedAndDoesNotReadMetadata() {
        Thread.currentThread().interrupt()
        try {
            rejected { SourcePathChecks.requireDocument(path, false) }
            assertTrue(Thread.currentThread().isInterrupted)
            verifyNoInteractions(provider)
        } finally { Thread.interrupted() }
    }

    private fun attributes(directory: Boolean = false, regular: Boolean = false, symbolic: Boolean = false) {
        val attrs = mock(BasicFileAttributes::class.java)
        `when`(attrs.isDirectory).thenReturn(directory)
        `when`(attrs.isRegularFile).thenReturn(regular)
        `when`(attrs.isSymbolicLink).thenReturn(symbolic)
        doReturn(attrs).`when`(provider).readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    }

    private fun rejected(action: () -> Unit) {
        try { action(); fail("Expected unsafe source metadata to be rejected") }
        catch (_: IOException) { }
    }
}
