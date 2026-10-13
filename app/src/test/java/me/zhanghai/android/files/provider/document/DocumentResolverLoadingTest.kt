/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.document

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.ContentObserver
import android.database.Cursor
import android.database.MatrixCursor
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.DocumentsContract
import java.io.FileNotFoundException
import java.lang.ref.WeakReference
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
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
    fun externalStorageRootWithoutVolumeSeparatorFallsBackToChildQuery() {
        val rootId = "primary"
        val markerId = "$rootId:$VAULT_MARKER"
        val provider = DocumentProvider(listOf(Entry(markerId, rootId, VAULT_MARKER)))

        withProvider(DocumentsContractCompat.EXTERNAL_STORAGE_PROVIDER_AUTHORITY, provider, rootId) {
            val markerUri = DocumentResolver.getDocumentUri(it.resolve(VAULT_MARKER) as DocumentResolver.Path)

            assertEquals(markerId, DocumentsContract.getDocumentId(markerUri))
            assertTrue("Malformed volume IDs must not be guessed", provider.documentQueries.isEmpty())
            assertEquals(listOf(rootId), provider.childQueries)
        }
    }

    @Test
    fun directoriesFirstSortRejectionRetriesSimpleSortBeforeUnsorted() {
        assertSortRetry(
            UnsupportedOperationException("CASE sort is unsupported"),
            listOf(caseSortOrder(), "${DocumentsContract.Document.COLUMN_SIZE} DESC")
        )
    }

    @Test
    fun sqliteCaseSortRejectionRetriesSimpleSort() {
        assertSortRetry(
            SQLiteException("CASE expression is unsupported"),
            listOf(caseSortOrder(), "${DocumentsContract.Document.COLUMN_SIZE} DESC")
        )
    }

    @Test
    fun simpleSortRejectionFallsBackToUnsortedQuery() {
        val caseSort = caseSortOrder()
        val simpleSort = "${DocumentsContract.Document.COLUMN_SIZE} DESC"
        val provider = SortOrderProvider(mapOf(
            caseSort to UnsupportedOperationException("CASE sort is unsupported"),
            simpleSort to IllegalArgumentException("Simple sort is unsupported")
        ))
        withProvider("document.sort.${UUID.randomUUID()}", provider, "root") { root ->
            visitEmptyDirectory(root, caseSort)

            assertEquals(listOf(caseSort, simpleSort, null), provider.sortOrders)
        }
    }

    @Test
    fun permissionFailureDoesNotRetrySortOrder() {
        val sortOrder = caseSortOrder()
        val provider = SortOrderProvider(
            emptyMap(), rejectAllSortOrdersWith = SecurityException("Permission denied")
        )
        withProvider("document.sort.${UUID.randomUUID()}", provider, "root") { root ->
            val exception = try {
                visitEmptyDirectory(root, sortOrder)
                throw AssertionError("Expected permission failure")
            } catch (exception: ResolverException) {
                exception
            }

            assertTrue(exception.cause is SecurityException)
            assertEquals(listOf(sortOrder), provider.sortOrders)
        }
    }

    @Test
    fun mutationDuringSnapshotRestartsWithFreshCacheEpoch() {
        val authority = "document.epoch.${UUID.randomUUID()}"
        val rootId = "root"
        val entries = listOf(
            Entry("$rootId/first.txt", rootId, "first.txt"),
            Entry("$rootId/second.txt", rootId, "second.txt"),
            Entry("$rootId/unrelated.txt", rootId, "unrelated.txt")
        )
        val provider = DocumentProvider(entries)

        withProvider(authority, provider, rootId) { root ->
            var snapshotCount = 0
            val children = mutableListOf<DocumentResolver.Path>()
            DocumentResolver.visitChildrenSnapshots(
                root as DocumentResolver.Path, null, CancellationSignal()
            ) { iterator, isComplete ->
                ++snapshotCount
                if (snapshotCount == 1) {
                    assertTrue(iterator.hasNext())
                    iterator.next()
                    try {
                        DocumentResolver.rename(
                            root.resolve("unrelated.txt") as DocumentResolver.Path, "renamed.txt"
                        )
                    } catch (ignored: ResolverException) {
                        // The test provider does not implement rename; invalidation occurs first.
                    }
                    while (iterator.hasNext()) iterator.next()
                    throw AssertionError("Expected the stale snapshot to be invalidated")
                }
                assertTrue(isComplete)
                while (iterator.hasNext()) children += iterator.next().path
            }

            assertEquals(2, snapshotCount)
            assertEquals(3, children.size)
            val childQueryCount = provider.childQueries.size
            children.forEach { DocumentResolver.getDocumentUri(it) }
            assertEquals(
                "Fresh snapshot rows should be cached instead of querying siblings per child",
                childQueryCount,
                provider.childQueries.size
            )
        }
    }

    @Test
    fun equalPathRefreshKeepsReverseReferenceToWeakMapKeyForRenameCleanup() {
        val authority = "document.rename-cache.${UUID.randomUUID()}"
        val rootId = "root"
        val documentId = "$rootId/old-name.txt"
        val provider = DocumentProvider(listOf(Entry(documentId, rootId, "old-name.txt")))

        withProvider(authority, provider, rootId) { root ->
            fun readChildPath(): DocumentResolver.Path {
                var childPath: DocumentResolver.Path? = null
                DocumentResolver.visitChildrenSnapshots(
                    root as DocumentResolver.Path, null, CancellationSignal()
                ) { iterator, isComplete ->
                    assertTrue(isComplete)
                    while (iterator.hasNext()) childPath = iterator.next().path
                }
                return childPath!!
            }

            val originalPath = readChildPath()
            val refreshedPath = readChildPath()
            assertEquals(originalPath, refreshedPath)
            assertNotSame("Each snapshot should create a new equal Path instance", originalPath, refreshedPath)

            val pathReference = findCachedPathReference(originalPath)
            if (pathReference.get() !== originalPath) {
                // Simulate GC of the second snapshot's equal Path deterministically. With the
                // fixed cache update, the WeakHashMap's original key remains the weak target.
                pathReference.clear()
                pathReference.enqueue()
            }

            provider.renameEntry(documentId, "new-name.txt")
            readChildPath()

            val oldPathLookup = try {
                DocumentResolver.getDocumentUri(originalPath)
                throw AssertionError("A renamed document must not remain cached under its old path")
            } catch (exception: ResolverException) {
                exception
            }
            assertTrue(oldPathLookup.cause is FileNotFoundException)
        }
    }

    private fun findCachedPathReference(path: DocumentResolver.Path): WeakReference<*> {
        val field = DocumentResolver::class.java
            .getDeclaredField("pathByParentAndDocumentId").apply { isAccessible = true }
        val pathReferences = field.get(DocumentResolver) as Map<*, *>
        return pathReferences.values.filterIsInstance<WeakReference<*>>()
            .single { it.get() == path }
    }

    private fun assertSortRetry(expectedFailure: RuntimeException, expectedSortOrders: List<String?>) {
        val sortOrder = caseSortOrder()
        val simpleSortOrder = "${DocumentsContract.Document.COLUMN_SIZE} DESC"
        val provider = SortOrderProvider(mapOf(sortOrder to expectedFailure))
        withProvider("document.sort.${UUID.randomUUID()}", provider, "root") { root ->
            visitEmptyDirectory(root, sortOrder)

            assertEquals(expectedSortOrders, provider.sortOrders)
            assertEquals(simpleSortOrder, provider.sortOrders.last())
        }
    }

    private fun visitEmptyDirectory(root: java8.nio.file.Path, sortOrder: String) {
        DocumentResolver.visitChildrenSnapshots(
            root as DocumentResolver.Path, sortOrder, CancellationSignal()
        ) { children, isComplete ->
            assertTrue(isComplete)
            assertFalse(children.hasNext())
        }
    }

    private fun caseSortOrder(): String =
        "CASE WHEN ${DocumentsContract.Document.COLUMN_MIME_TYPE} = " +
            "'${DocumentsContract.Document.MIME_TYPE_DIR}' THEN 0 ELSE 1 END ASC, " +
            "${DocumentsContract.Document.COLUMN_SIZE} DESC"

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
                assertTrue("Observer must be registered before the query", provider.observerWasRegisteredBeforeQuery)
                assertTrue("The canonical bare children URI must also be observed before query",
                    provider.bareObserverWasRegisteredBeforeQuery)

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

    @Test
    fun bareChildrenNotificationDuringQueryTriggersLoadingSnapshotRequery() {
        val authority = "document.bare-notify.${UUID.randomUUID()}"
        val rootId = "root"
        val provider = BareNotificationLoadingProvider()
        withProvider(authority, provider, rootId) { root ->
            val executor = Executors.newSingleThreadExecutor()
            try {
                val future = executor.submit<Uri> {
                    DocumentResolver.getDocumentUri(
                        root.resolve(VAULT_MARKER) as DocumentResolver.Path
                    )
                }
                assertTrue(provider.initialQuery.await(5, TimeUnit.SECONDS))
                assertTrue("The provider query should use the tree URI", provider.queryWasUsingTreeUri)
                assertTrue(provider.treeObserverWasRegisteredBeforeQuery)
                assertTrue(provider.bareObserverWasRegisteredBeforeQuery)

                val uri = future.get(5, TimeUnit.SECONDS)
                assertEquals("$rootId/$VAULT_MARKER", DocumentsContract.getDocumentId(uri))
                assertEquals(2, provider.queryCount)
                val shadowContentResolver = shadowOf(
                    RuntimeEnvironment.getApplication().contentResolver
                )
                assertTrue(shadowContentResolver.getContentObservers(provider.queriedTreeUri).isEmpty())
                assertTrue(shadowContentResolver.getContentObservers(provider.bareChildrenUri).isEmpty())
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun cursorNotificationUriTriggersRequeryAndRetainsEarlyChange() {
        val authority = "document.cursor-notify.${UUID.randomUUID()}"
        val rootId = "root"
        val provider = CursorNotificationLoadingProvider(authority)
        withProvider(authority, provider, rootId) { root ->
            val executor = Executors.newSingleThreadExecutor()
            try {
                val future = executor.submit<Uri> {
                    DocumentResolver.getDocumentUri(
                        root.resolve(VAULT_MARKER) as DocumentResolver.Path
                    )
                }
                assertTrue(provider.extrasRequested.await(5, TimeUnit.SECONDS))
                assertTrue(
                    "Cursor notification URI should be observed before extras are read",
                    shadowOf(RuntimeEnvironment.getApplication().contentResolver)
                        .getContentObservers(provider.customNotificationUri).isNotEmpty()
                )
                RuntimeEnvironment.getApplication().contentResolver.notifyChange(
                    provider.customNotificationUri, null
                )
                provider.releaseExtras.countDown()

                val uri = future.get(5, TimeUnit.SECONDS)
                assertEquals("$rootId/$VAULT_MARKER", DocumentsContract.getDocumentId(uri))
                assertEquals(2, provider.queryCount)
                assertTrue(
                    shadowOf(RuntimeEnvironment.getApplication().contentResolver)
                        .getContentObservers(provider.customNotificationUri).isEmpty()
                )
            } finally {
                provider.releaseExtras.countDown()
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun cursorObserverTriggersRequeryWhenNotificationUriIsNull() {
        val authority = "document.cursor-observer.${UUID.randomUUID()}"
        val rootId = "root"
        val provider = CursorObserverLoadingProvider()
        withProvider(authority, provider, rootId) { root ->
            val executor = Executors.newSingleThreadExecutor()
            try {
                val future = executor.submit<Uri> {
                    DocumentResolver.getDocumentUri(
                        root.resolve(VAULT_MARKER) as DocumentResolver.Path
                    )
                }
                assertTrue(provider.extrasRequested.await(5, TimeUnit.SECONDS))
                assertTrue(
                    "The cursor observer should be attached before loading extras are read",
                    provider.cursorObserverAttached.await(5, TimeUnit.SECONDS)
                )
                assertTrue("The first cursor must not expose a notification URI", provider.notificationUriWasNull)
                provider.notifyCursorObserver()
                provider.releaseExtras.countDown()

                val uri = future.get(5, TimeUnit.SECONDS)
                assertEquals("$rootId/$VAULT_MARKER", DocumentsContract.getDocumentId(uri))
                assertEquals("A cursor observer change should trigger a fresh query", 2, provider.queryCount)
                assertTrue("The cursor observer should be detached after the query", provider.cursorObserverDetached)
            } finally {
                provider.releaseExtras.countDown()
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

    private open class DocumentProvider(entries: List<Entry>) : ContentProvider() {
        private val entries = entries.toMutableList()

        val documentQueries = mutableListOf<String>()
        val childQueries = mutableListOf<String>()

        fun renameEntry(documentId: String, displayName: String) {
            val index = entries.indexOfFirst { it.id == documentId }
            if (index == -1) throw AssertionError("Missing fixture document $documentId")
            entries[index] = entries[index].copy(name = displayName)
        }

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

    private class SortOrderProvider(
        private val failuresBySortOrder: Map<String, RuntimeException>,
        private val rejectAllSortOrdersWith: RuntimeException? = null
    ) : DocumentProvider(emptyList()) {
        val sortOrders = mutableListOf<String?>()

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            sortOrders += sortOrder
            if (sortOrder != null) {
                val failure = rejectAllSortOrdersWith ?: failuresBySortOrder[sortOrder]
                if (failure != null) throw failure
            }
            return MatrixCursor(projection ?: DEFAULT_COLUMNS)
        }
    }

    private class LoadingDirectoryProvider : DocumentProvider(emptyList()) {
        val initialQuery = CountDownLatch(1)
        @Volatile
        var markerAvailable = false
        @Volatile
        var queryCount = 0
        @Volatile
        var observerWasRegisteredBeforeQuery = false
        @Volatile
        var bareObserverWasRegisteredBeforeQuery = false

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            queryCount++
            val contentResolver = context!!.contentResolver
            val shadowContentResolver = shadowOf(contentResolver)
            observerWasRegisteredBeforeQuery = shadowContentResolver
                .getContentObservers(uri).isNotEmpty()
            bareObserverWasRegisteredBeforeQuery = shadowContentResolver.getContentObservers(
                DocumentsContract.buildChildDocumentsUri(
                    uri.authority!!, DocumentsContract.getDocumentId(uri)
                )
            ).isNotEmpty()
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

        }

        companion object {
            private const val ROOT_ID = "root"
        }
    }

    private class BareNotificationLoadingProvider : DocumentProvider(emptyList()) {
        val initialQuery = CountDownLatch(1)
        lateinit var queriedTreeUri: Uri
        lateinit var bareChildrenUri: Uri
        @Volatile
        var queryCount = 0
        @Volatile
        var queryWasUsingTreeUri = false
        @Volatile
        var treeObserverWasRegisteredBeforeQuery = false
        @Volatile
        var bareObserverWasRegisteredBeforeQuery = false

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            queryCount++
            queriedTreeUri = uri
            queryWasUsingTreeUri = DocumentsContract.isTreeUri(uri)
            bareChildrenUri = DocumentsContract.buildChildDocumentsUri(
                uri.authority!!, DocumentsContract.getDocumentId(uri)
            )
            val resolver = context!!.contentResolver
            val shadowContentResolver = shadowOf(resolver)
            treeObserverWasRegisteredBeforeQuery = shadowContentResolver
                .getContentObservers(uri).isNotEmpty()
            bareObserverWasRegisteredBeforeQuery = shadowContentResolver
                .getContentObservers(bareChildrenUri).isNotEmpty()
            val columns = projection ?: DEFAULT_COLUMNS
            if (queryCount == 1) {
                initialQuery.countDown()
                resolver.notifyChange(bareChildrenUri, null)
                return LoadingCursor(columns, resolver, bareChildrenUri).apply {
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

        private inner class LoadingCursor(
            columns: Array<out String>,
            resolver: android.content.ContentResolver,
            notificationUri: Uri
        ) : MatrixCursor(columns) {
            init {
                setNotificationUri(resolver, notificationUri)
            }

            override fun getExtras(): Bundle = Bundle().apply {
                putBoolean(DocumentsContract.EXTRA_LOADING, true)
            }
        }

        companion object {
            private const val ROOT_ID = "root"
        }
    }

    private class CursorNotificationLoadingProvider(authority: String) : DocumentProvider(emptyList()) {
        val extrasRequested = CountDownLatch(1)
        val releaseExtras = CountDownLatch(1)
        val customNotificationUri = Uri.parse("content://$authority/custom-change")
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
            if (queryCount == 1) {
                return BlockingLoadingCursor(columns, customNotificationUri).apply {
                    addRow(columns.map { column -> when (column) {
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID -> "root/other.txt"
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME -> "other.txt"
                        else -> null
                    } }.toTypedArray())
                }
            }
            return MatrixCursor(columns).apply {
                addRow(columns.map { column -> when (column) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> "root/$VAULT_MARKER"
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME -> VAULT_MARKER
                    else -> null
                } }.toTypedArray())
            }
        }

        private inner class BlockingLoadingCursor(columns: Array<out String>, notificationUri: Uri) :
            MatrixCursor(columns) {
            init {
                setNotificationUri(RuntimeEnvironment.getApplication().contentResolver, notificationUri)
            }

            override fun getExtras(): Bundle {
                extrasRequested.countDown()
                check(releaseExtras.await(5, TimeUnit.SECONDS)) { "Timed out waiting to release extras" }
                return Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
            }
        }
    }

    private class CursorObserverLoadingProvider : DocumentProvider(emptyList()) {
        val extrasRequested = CountDownLatch(1)
        val releaseExtras = CountDownLatch(1)
        val cursorObserverAttached = CountDownLatch(1)
        @Volatile
        var queryCount = 0
        @Volatile
        var notificationUriWasNull = false
        @Volatile
        var cursorObserverDetached = false
        @Volatile
        private var cursorObserver: ContentObserver? = null

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            queryCount++
            val columns = projection ?: DEFAULT_COLUMNS
            if (queryCount == 1) {
                return ObserverLoadingCursor(columns).apply {
                    addRow(columns.map { column -> when (column) {
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID -> "root/other.txt"
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME -> "other.txt"
                        else -> null
                    } }.toTypedArray())
                }
            }
            return MatrixCursor(columns).apply {
                addRow(columns.map { column -> when (column) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> "root/$VAULT_MARKER"
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME -> VAULT_MARKER
                    else -> null
                } }.toTypedArray())
            }
        }

        fun notifyCursorObserver() {
            checkNotNull(cursorObserver).onChange(false)
        }

        private inner class ObserverLoadingCursor(columns: Array<out String>) : MatrixCursor(columns) {
            override fun registerContentObserver(observer: ContentObserver) {
                super.registerContentObserver(observer)
                cursorObserver = observer
                cursorObserverAttached.countDown()
            }

            override fun unregisterContentObserver(observer: ContentObserver) {
                super.unregisterContentObserver(observer)
                if (cursorObserver === observer) {
                    cursorObserver = null
                    cursorObserverDetached = true
                }
            }

            override fun getExtras(): Bundle {
                notificationUriWasNull = notificationUri == null
                extrasRequested.countDown()
                check(releaseExtras.await(5, TimeUnit.SECONDS)) {
                    "Timed out waiting to release cursor extras"
                }
                return Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
            }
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
