/* Copyright (c) 2026 Cryptomator vault integration contributors. */

package me.zhanghai.android.files.cryptomator

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.deltavault.core.RemoteStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowParcelFileDescriptor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [PipeAwareDescriptorShadow::class])
class VaultImportSourceTest {
    @Before
    fun resetUnknownDescriptors() {
        PipeAwareDescriptorShadow.unknownDescriptors.clear()
    }

    @Test
    fun missingAndNegativeMetadataSizesUseRegularDescriptorLength() {
        val bytes = byteArrayOf(4, 7, 1, 9)
        for (reportedSize in listOf(null, -1L)) {
            val provider = SourceProvider(bytes).apply {
                includeSizeColumn = reportedSize != null
                size = reportedSize
            }
            withProvider(provider) { resolver, uri ->
                val source = VaultImportSource(resolver, uri) {}
                try {
                    val reader = source.prepare()
                    assertEquals(bytes.size.toLong(), reader.size())
                    assertArrayEquals(bytes, read(reader, bytes.size))
                    assertEquals(1, provider.openCount.get())
                } finally {
                    source.close()
                }
            }
        }
    }

    @Test
    fun unknownSizePipeIsCountedAndReopenedForTransfer() {
        val bytes = byteArrayOf(3, 1, 4, 1, 5)
        val provider = SourceProvider().apply {
            pipeContents = listOf(bytes, bytes)
            includeSizeColumn = true
            size = null
        }
        withProvider(provider) { resolver, uri ->
            val source = VaultImportSource(resolver, uri) {}
            try {
                val reader = source.prepare()
                assertEquals(bytes.size.toLong(), reader.size())
                assertArrayEquals(bytes, read(reader, bytes.size))
                assertEquals("count and transfer each open the URI once", 2, provider.openCount.get())
                assertEquals(-1L, provider.returnedDescriptor!!.statSize)
            } finally {
                source.close()
            }
        }
    }

    @Test
    fun sizedPipeUsesMetadataWithoutACountingPass() {
        val bytes = byteArrayOf(2, 7, 1, 8)
        val provider = SourceProvider().apply {
            pipeContents = listOf(bytes)
            includeSizeColumn = true
            size = bytes.size.toLong()
        }
        withProvider(provider) { resolver, uri ->
            val source = VaultImportSource(resolver, uri) {}
            try {
                val reader = source.prepare()
                assertArrayEquals(bytes, read(reader, bytes.size))
                assertEquals(1, provider.openCount.get())
                assertEquals(-1L, provider.returnedDescriptor!!.statSize)
            } finally {
                source.close()
            }
        }
    }

    @Test
    fun unknownSizeEmptyPipeCompletesOnReaderSizeCheck() {
        val provider = SourceProvider().apply { pipeContents = listOf(byteArrayOf(), byteArrayOf()) }
        withProvider(provider) { resolver, uri ->
            val source = VaultImportSource(resolver, uri) {}
            try {
                val reader = source.prepare()
                assertEquals(0L, reader.size())
                assertEquals(2, provider.openCount.get())
            } finally {
                source.close()
            }
        }
    }

    @Test
    fun changedSecondPassShorterOrLongerFailsBeforePublicationCanComplete() {
        val first = byteArrayOf(1, 2, 3, 4)
        for (second in listOf(byteArrayOf(1, 2), byteArrayOf(1, 2, 3, 4, 5))) {
            val provider = SourceProvider().apply { pipeContents = listOf(first, second) }
            withProvider(provider) { resolver, uri ->
                val source = VaultImportSource(resolver, uri) {}
                try {
                    val reader = source.prepare()
                    try {
                        reader.readFully(0, ByteArray(first.size), 0, first.size)
                        throw AssertionError("second pass length change must be rejected")
                    } catch (_: IOException) {
                        // The fixed-length reader rejects both early EOF and extra data at EOF.
                    }
                    assertEquals(2, provider.openCount.get())
                } finally {
                    source.close()
                }
            }
        }
    }

    @Test
    fun largeDeclaredAssetSliceDoesNotNarrowLengthToInt() {
        val bytes = byteArrayOf(8, 6, 7, 5)
        val provider = SourceProvider(bytes).apply {
            declaredLength = Int.MAX_VALUE.toLong() + 100
        }
        withProvider(provider) { resolver, uri ->
            val source = VaultImportSource(resolver, uri) {}
            try {
                val reader = source.prepare()
                assertEquals(provider.declaredLength!!.toLong(), reader.size())
                val prefix = ByteArray(bytes.size)
                reader.readFully(0, prefix, 0, prefix.size)
                assertArrayEquals(bytes, prefix)
            } finally {
                source.close()
            }
        }
    }

    @Test
    fun smallAssetSliceHonorsOffsetAndExcludesTrailingContainerBytes() {
        val provider = SourceProvider(byteArrayOf(99, 4, 3, 2, 88)).apply {
            startOffset = 1
            declaredLength = 3
        }
        withProvider(provider) { resolver, uri ->
            val source = VaultImportSource(resolver, uri) {}
            try {
                val reader = source.prepare()
                assertEquals(3L, reader.size())
                assertArrayEquals(byteArrayOf(4, 3, 2), read(reader, 3))
            } finally {
                source.close()
            }
        }
    }

    @Test
    fun cancellationDuringOpenClosesTheLateReturnedDescriptor() {
        val provider = SourceProvider(byteArrayOf(1)).apply {
            openEntered = CountDownLatch(1)
            continueOpen = CountDownLatch(1)
        }
        withProvider(provider) { resolver, uri ->
            val source = VaultImportSource(resolver, uri) {}
            var failure: Throwable? = null
            val worker = Thread {
                try {
                    source.prepare()
                } catch (e: Throwable) {
                    failure = e
                }
            }
            worker.start()
            assertTrue(provider.openEntered!!.await(5, TimeUnit.SECONDS))
            source.close()
            provider.continueOpen!!.countDown()
            worker.join(5_000)
            assertFalse("cancelled provider open must return", worker.isAlive)
            assertNotNull("prepare must observe cancellation", failure)
            assertNotNull(provider.returnedDescriptor)
            assertFalse("a descriptor returned after cancellation is closed", provider.returnedDescriptor!!.fileDescriptor.valid())
        }
    }

    @Test
    fun cancellationDuringBlockedQueryClosesTheLateCursor() {
        val provider = SourceProvider(byteArrayOf(1)).apply {
            queryEntered = CountDownLatch(1)
            continueQuery = CountDownLatch(1)
        }
        withProvider(provider) { resolver, uri ->
            val source = VaultImportSource(resolver, uri) {}
            var failure: Throwable? = null
            val worker = Thread {
                try {
                    source.prepare()
                } catch (e: Throwable) {
                    failure = e
                }
            }
            worker.start()
            try {
                assertTrue(provider.queryEntered!!.await(5, TimeUnit.SECONDS))
                source.close()
            } finally {
                provider.continueQuery!!.countDown()
                worker.join(5_000)
            }
            assertFalse("cancelled metadata query must return", worker.isAlive)
            assertNotNull("prepare must observe cancellation", failure)
            assertNotNull(provider.returnedCursor)
            assertTrue("cursor returned after cancellation is closed", provider.returnedCursor!!.isClosed)
            assertEquals(0, provider.openCount.get())
        }
    }

    @Test
    fun cancellationAfterUnknownSizeCountReadClosesTheActiveDescriptor() {
        val countReadCheckpoint = CountDownLatch(1)
        val resumeCounting = CountDownLatch(1)
        val checkpointCount = AtomicInteger()
        val provider = SourceProvider().apply { blockingPipe = true }
        withProvider(provider) { resolver, uri ->
            val source = VaultImportSource(resolver, uri) {
                if (checkpointCount.incrementAndGet() == 6) {
                    countReadCheckpoint.countDown()
                    check(resumeCounting.await(5, TimeUnit.SECONDS)) { "Counting checkpoint was not released" }
                }
            }
            var failure: Throwable? = null
            val worker = Thread {
                try {
                    source.prepare()
                } catch (e: Throwable) {
                    failure = e
                }
            }
            worker.start()
            try {
                assertTrue("unknown-size count read must reach its post-read checkpoint",
                    countReadCheckpoint.await(5, TimeUnit.SECONDS))
                val descriptor = provider.returnedDescriptor
                assertNotNull(descriptor)
                source.close()
                assertFalse("source.close closes the active descriptor immediately", descriptor!!.fileDescriptor.valid())
            } finally {
                resumeCounting.countDown()
                source.close()
                try {
                    provider.pipeWriter?.close()
                } finally {
                    worker.join(5_000)
                }
            }
            assertFalse("the cancelled counting pass must return", worker.isAlive)
            assertNotNull("prepare must fail after source cancellation", failure)
        }
    }

    private fun read(reader: RemoteStore.Reader, size: Int): ByteArray = ByteArray(size).also {
        if (size > 0) reader.readFully(0, it, 0, size)
    }

    private fun withProvider(provider: SourceProvider, block: (android.content.ContentResolver, Uri) -> Unit) {
        val context = RuntimeEnvironment.getApplication()
        val authority = "me.zhanghai.android.files.test.vaultimport.${AUTHORITIES.incrementAndGet()}"
        val info = ProviderInfo().apply { this.authority = authority }
        provider.attachInfo(context, info)
        ShadowContentResolver.registerProviderInternal(authority, provider)
        val uri = Uri.parse("content://$authority/input")
        try {
            block(context.contentResolver, uri)
        } finally {
            provider.deleteTempFile()
        }
    }

    private class SourceProvider(initialContents: ByteArray? = null) : ContentProvider() {
        private val file = File.createTempFile("vault-import-source-", ".bin", RuntimeEnvironment.getApplication().cacheDir)
        private var pipeIndex = 0
        var includeSizeColumn = false
        var size: Long? = null
        var declaredLength: Long? = null
        var startOffset: Long = 0
        var pipeContents: List<ByteArray>? = null
        val openCount = AtomicInteger()
        var openEntered: CountDownLatch? = null
        var continueOpen: CountDownLatch? = null
        var queryEntered: CountDownLatch? = null
        var continueQuery: CountDownLatch? = null
        var blockingPipe = false
        var pipeWriter: ParcelFileDescriptor? = null
        @Volatile var returnedDescriptor: ParcelFileDescriptor? = null
        @Volatile var returnedCursor: MatrixCursor? = null

        init {
            if (initialContents != null) file.writeBytes(initialContents)
        }

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            queryEntered?.countDown()
            continueQuery?.await(5, TimeUnit.SECONDS)
            val columns = if (includeSizeColumn) {
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            } else {
                arrayOf(OpenableColumns.DISPLAY_NAME)
            }
            val cursor = MatrixCursor(columns)
            val row: Array<Any?> = if (includeSizeColumn) {
                arrayOf<Any?>("sample.bin", size)
            } else {
                arrayOf("sample.bin")
            }
            cursor.addRow(row)
            returnedCursor = cursor
            return cursor
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).also { returnedDescriptor = it }

        override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor {
            openCount.incrementAndGet()
            openEntered?.countDown()
            continueOpen?.await(5, TimeUnit.SECONDS)
            val payloads = pipeContents
            val descriptor = if (payloads != null) {
                val pipe = ParcelFileDescriptor.createPipe()
                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { output ->
                    output.write(payloads[minOf(pipeIndex++, payloads.lastIndex)])
                }
                pipe[0]
            } else if (blockingPipe) {
                val pipe = ParcelFileDescriptor.createPipe()
                pipeWriter = pipe[1]
                pipe[0]
            } else {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            val returnedDescriptor = if (payloads != null || blockingPipe) {
                descriptor.also { PipeAwareDescriptorShadow.unknownDescriptors.add(it.fileDescriptor) }
            } else descriptor
            this.returnedDescriptor = returnedDescriptor
            return AssetFileDescriptor(
                returnedDescriptor,
                startOffset,
                declaredLength ?: AssetFileDescriptor.UNKNOWN_LENGTH,
            )
        }

        override fun getType(uri: Uri): String = "application/octet-stream"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
            throw UnsupportedOperationException()

        fun deleteTempFile() {
            file.delete()
        }
    }

    private companion object {
        val AUTHORITIES = AtomicInteger()
    }
}

/** Model Android's unknown pipe size through ContentResolver's descriptor wrappers. */
@Implements(ParcelFileDescriptor::class)
class PipeAwareDescriptorShadow : ShadowParcelFileDescriptor() {
    @RealObject private lateinit var descriptor: ParcelFileDescriptor

    @Implementation
    override fun getStatSize(): Long =
        if (unknownDescriptors.contains(descriptor.fileDescriptor)) -1L else super.getStatSize()

    companion object {
        val unknownDescriptors: MutableSet<FileDescriptor> =
            Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap<FileDescriptor, Boolean>()))
    }
}
