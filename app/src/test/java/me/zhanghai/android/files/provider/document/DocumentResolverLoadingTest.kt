/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.document

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.ContentObserver
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.app.contentResolver
import me.zhanghai.android.files.compat.DocumentsContractCompat
import me.zhanghai.android.files.provider.content.resolver.ResolverException
import me.zhanghai.android.files.provider.document.resolver.DocumentResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class DocumentResolverLoadingTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test
    fun externalStorageVolumeRootChildDoesNotListAllChildren() {
        val volumeId = UUID.randomUUID().toString().substring(0, 8).uppercase()
        val rootId = "$volumeId:"
        val markerId = "$rootId${VAULT_MARKER}"
        val provider = DocumentProvider(listOf(Entry(markerId, rootId, VAULT_MARKER)))

        withProvider(DocumentsContractCompat.EXTERNAL_STORAGE_PROVIDER_AUTHORITY, provider, rootId) {
            val markerPath = it.resolve(VAULT_MARKER)

            assertEquals(
                markerId,
                DocumentsContract.getDocumentId(
                    DocumentResolver.getDocumentUri(markerPath as DocumentResolver.Path)
                )
            )
            assertEquals("Expected direct candidate-ID lookup", listOf(markerId), provider.documentQueries)
            assertTrue("Volume-root lookup must not enumerate children", provider.childQueries.isEmpty())
        }
    }

    @Test
    fun externalStorageFolderChildAndMissingMarkerDoNotListAllChildren() {
        val volumeId = UUID.randomUUID().toString().substring(0, 8).uppercase()
        val rootId = "$volumeId:"
        val folderId = "${rootId}DCIM"
        val markerId = "$folderId/$VAULT_MARKER"
        val provider = DocumentProvider(listOf(
            Entry(folderId, rootId, "DCIM", isDirectory = true),
            Entry(markerId, folderId, VAULT_MARKER)
        ))

        withProvider(DocumentsContractCompat.EXTERNAL_STORAGE_PROVIDER_AUTHORITY, provider, rootId) {
            val folderMarkerPath = it.resolve("DCIM").resolve(VAULT_MARKER)
            assertEquals(
                markerId,
                DocumentsContract.getDocumentId(
                    DocumentResolver.getDocumentUri(folderMarkerPath as DocumentResolver.Path)
                )
            )
            assertTrue("Known volume IDs should resolve without child-list queries", provider.childQueries.isEmpty())

            val missingMarkerPath = it.resolve("DCIM").resolve("missing.$VAULT_MARKER")
            val exception = try {
                DocumentResolver.getDocumentUri(missingMarkerPath as DocumentResolver.Path)
                throw AssertionError("A missing child marker must fail")
            } catch (exception: ResolverException) {
                exception
            }
            assertTrue(exception.cause is FileNotFoundException)
            assertTrue("Missing-marker lookup must not enumerate siblings", provider.childQueries.isEmpty())
        }
    }

    @Test
    fun loadingDirectoryWaitsForNotificationBeforeTreatingMarkerAsMissing() {
        val authority = "document.loading.${UUID.randomUUID()}"
        val rootId = "root"
        val provider = LoadingDirectoryProvider()
        withProvider(authority, provider, rootId) { root ->
            val markerPath = root.resolve(VAULT_MARKER)
            val executor = Executors.newSingleThreadExecutor()
            try {
                val future = executor.submit<Uri> {
                    DocumentResolver.getDocumentUri(markerPath as DocumentResolver.Path)
                }
                assertTrue("Expected the initial loading query", provider.initialQuery.await(5, TimeUnit.SECONDS))
                assertTrue(
                    "Expected the resolver to wait on the loading cursor",
                    provider.observerRegistered.await(5, TimeUnit.SECONDS)
                )

                provider.markerAvailable = true
                RuntimeEnvironment.getApplication().contentResolver.notifyChange(
                    provider.childrenUri(root.documentTreeUri, rootId), null
                )

                val uri = future.get(5, TimeUnit.SECONDS)
                assertEquals(
                    "$rootId/$VAULT_MARKER",
                    DocumentsContract.getDocumentId(uri)
                )
                assertEquals("The directory should be requeried after the notification", 2, provider.queryCount)
            } finally {
                executor.shutdownNow()
            }
        }
    }

    private fun withProvider(
        authority: String,
        provider: ContentProvider,
        rootId: String,
        block: (java8.nio.file.Path) -> Unit
    ) {
        provider.attachInfo(RuntimeEnvironment.getApplication(), ProviderInfo().apply {
            this.authority = authority
            exported = true
            grantUriPermissions = true
        })
        ShadowContentResolver.registerProviderInternal(authority, provider)
        val rootUri = DocumentsContract.buildTreeDocumentUri(authority, rootId)
        val root = rootUri.createDocumentTreeRootPath()
        try {
            block(root)
        } finally {
            root.fileSystem.close()
            provider.shutdown()
        }
    }

    private data class Entry(
        val id: String,
        val parentId: String,
        val name: String,
        val isDirectory: Boolean = false
    )

    private open class DocumentProvider(private val entries: List<Entry>) : ContentProvider() {
        val documentQueries = mutableListOf<String>()
        val childQueries = mutableListOf<String>()

        override fun onCreate() = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            val isChildrenQuery = uri.lastPathSegment == "children"
            val parentId = DocumentsContract.getDocumentId(uri)
            val matches = if (isChildrenQuery) {
                childQueries += parentId
                entries.filter { it.parentId == parentId }
            } else {
                val documentId = parentId
                documentQueries += documentId
                entries.filter { it.id == documentId }
            }
            val columns = projection ?: DEFAULT_COLUMNS
            return MatrixCursor(columns).apply {
                matches.forEach { entry -> addRow(columns.map { column ->
                    when (column) {
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID -> entry.id
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME -> entry.name
                        DocumentsContract.Document.COLUMN_MIME_TYPE -> if (entry.isDirectory) {
                            DocumentsContract.Document.MIME_TYPE_DIR
                        } else {
                            "application/octet-stream"
                        }
                        else -> null
                    }
                }.toTypedArray()) }
            }
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
            throw UnsupportedOperationException()
        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?
        ): Int = throw UnsupportedOperationException()
    }

    private class LoadingDirectoryProvider : DocumentProvider(emptyList()) {
        val initialQuery = CountDownLatch(1)
        val observerRegistered = CountDownLatch(1)
        @Volatile
        var markerAvailable = false
        @Volatile
        var queryCount = 0

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            queryCount++
            val columns = projection ?: DEFAULT_COLUMNS
            if (!markerAvailable) {
                initialQuery.countDown()
                return LoadingCursor(columns, uri).apply {
                    addRow(columns.map { column -> when (column) {
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID -> "$ROOT_ID/other.txt"
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME -> "other.txt"
                        else -> null
                    } }.toTypedArray())
                }
            }
            return MatrixCursor(columns).apply {
                addRow(columns.map { column -> when (column) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> "$ROOT_ID/$VAULT_MARKER"
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME -> VAULT_MARKER
                    else -> null
                } }.toTypedArray())
            }
        }

        fun childrenUri(treeUri: Uri, documentId: String): Uri =
            DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)

        private inner class LoadingCursor(columns: Array<out String>, notificationUri: Uri) :
            MatrixCursor(columns) {
            init {
                setNotificationUri(RuntimeEnvironment.getApplication().contentResolver, notificationUri)
            }

            override fun getExtras(): Bundle = Bundle().apply {
                putBoolean(DocumentsContract.EXTRA_LOADING, true)
            }

            override fun registerContentObserver(observer: ContentObserver) {
                super.registerContentObserver(observer)
                observerRegistered.countDown()
            }
        }

        companion object {
            private const val ROOT_ID = "root"
        }
    }

    companion object {
        private const val VAULT_MARKER = "vault.cryptomator"
        private val DEFAULT_COLUMNS = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
    }
}
