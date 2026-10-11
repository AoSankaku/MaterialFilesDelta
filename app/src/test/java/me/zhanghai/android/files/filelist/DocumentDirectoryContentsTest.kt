/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.DocumentsContract
import java.io.IOException
import java.util.UUID
import java8.nio.file.Path
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.document.createDocumentTreeRootPath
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
class DocumentDirectoryContentsTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test
    fun hiddenOnlyTreeUsesMetadataFromDirectoryListings() {
        val provider = DirectoryProvider(listOf(
            Node("sd", null, "SD card", directory = true),
            Node("hidden", "sd", ".hidden", directory = true),
            Node("file", "hidden", ".file", size = 7),
            Node("nested", "hidden", ".nested", directory = true),
            Node("nested-file", "nested", "data", size = 11)
        ))
        withProvider(provider) { root ->
            assertEquals(DirectoryContents(2, 18, 1), root.readDirectoryContents())
            assertEquals("Listed entries do not need a second individual metadata query", listOf("sd"),
                provider.individualQueries)
        }
    }

    @Test
    fun emptyHiddenFolderStillHasKnownZeroSize() {
        val provider = DirectoryProvider(listOf(
            Node("sd", null, "SD card", directory = true),
            Node("hidden", "sd", ".empty", directory = true)
        ))
        withProvider(provider) { root ->
            assertEquals(DirectoryContents(0, 0, 1), root.readDirectoryContents())
            assertEquals(listOf("sd"), provider.individualQueries)
        }
    }

    @Test
    fun unreadableHiddenSubtreeDoesNotReportAnIncorrectZeroSize() {
        val provider = DirectoryProvider(listOf(
            Node("sd", null, "SD card", directory = true),
            Node("hidden", "sd", ".hidden", directory = true)
        )).apply { unreadableDirectory = "hidden" }
        withProvider(provider) { root ->
            try {
                root.readDirectoryContents()
                throw AssertionError("Unreadable subtree must fail the calculation")
            } catch (exception: IOException) {
                assertTrue(exception.message.orEmpty().contains("unreadable hidden subtree"))
            }
        }
    }

    private fun withProvider(provider: DirectoryProvider, block: (Path) -> Unit) {
        val authority = "directory.contents.test.${UUID.randomUUID()}"
        provider.attachInfo(RuntimeEnvironment.getApplication(), ProviderInfo().apply {
            this.authority = authority
            exported = true
            grantUriPermissions = true
        })
        ShadowContentResolver.registerProviderInternal(authority, provider)
        val root = DocumentsContract.buildTreeDocumentUri(authority, "sd").createDocumentTreeRootPath()
        try {
            block(root)
        } finally {
            root.fileSystem.close()
            provider.shutdown()
        }
    }

    private data class Node(
        val id: String,
        val parent: String?,
        val name: String,
        val directory: Boolean = false,
        val size: Long = 0
    )

    /** Models a provider whose child-list metadata is available but individual hidden queries fail. */
    private class DirectoryProvider(private val nodes: List<Node>) : ContentProvider() {
        val individualQueries = mutableListOf<String>()
        var unreadableDirectory: String? = null

        override fun onCreate() = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            val documentId = DocumentsContract.getDocumentId(uri)
            val children = uri.lastPathSegment == "children"
            if (children && documentId == unreadableDirectory) {
                throw SecurityException("unreadable hidden subtree")
            }
            val matches = if (children) nodes.filter { it.parent == documentId } else {
                individualQueries += documentId
                nodes.filter { it.id == documentId && it.parent == null }
            }
            val columns = projection ?: arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_FLAGS
            )
            return MatrixCursor(columns).apply {
                for (node in matches) addRow(columns.map<String, Any?> { column ->
                    when (column) {
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID -> node.id
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME -> node.name
                        DocumentsContract.Document.COLUMN_MIME_TYPE -> if (node.directory)
                            DocumentsContract.Document.MIME_TYPE_DIR else "application/octet-stream"
                        DocumentsContract.Document.COLUMN_SIZE -> node.size
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED -> 0L
                        DocumentsContract.Document.COLUMN_FLAGS -> 0
                        else -> null
                    }
                }.toTypedArray())
            }
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
            throw UnsupportedOperationException()
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
            throw UnsupportedOperationException()
    }
}
