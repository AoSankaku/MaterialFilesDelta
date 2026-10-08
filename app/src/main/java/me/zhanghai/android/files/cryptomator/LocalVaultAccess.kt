package me.zhanghai.android.files.cryptomator

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import java8.nio.file.Path
import java.io.IOException

/** Maps shared-storage paths and validates exact SAF grants when document access requires one. */
object LocalVaultAccess {
    private const val AUTHORITY = "com.android.externalstorage.documents"
    private const val ACCESS_FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    @JvmStatic
    @Throws(IOException::class)
    fun expectedTree(root: Path): Uri = DocumentsContract.buildTreeDocumentUri(
        AUTHORITY, documentIdForPath(root.toAbsolutePath().normalize().toString())
    )

    internal fun documentIdForPath(path: String, userId: Int = android.os.Process.myUid() / 100000): String {
        val primary = Regex("^/storage/emulated/([0-9]+)(?:/(.*))?$").matchEntire(path)
        if (primary != null) {
            if (primary.groupValues[1].toIntOrNull() != userId) {
                throw IOException("The vault is outside this Android user storage.")
            }
            return "primary:" + primary.groupValues[2]
        }
        val removable = Regex("^/storage/([0-9A-Fa-f]{4}-[0-9A-Fa-f]{4})(?:/(.*))?$").matchEntire(path)
        if (removable != null) return removable.groupValues[1] + ":" + removable.groupValues[2]
        throw IOException("This vault must be opened through a selected document folder.")
    }

    @JvmStatic
    fun findGrantedTree(context: Context, expected: Uri): Uri? =
        context.contentResolver.persistedUriPermissions.firstOrNull {
            it.isReadPermission && it.isWritePermission && matches(it.uri, expected)
        }?.uri

    @JvmStatic
    fun pickerIntent(expected: Uri): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        .addFlags(ACCESS_FLAGS or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
        .putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri(
            AUTHORITY, DocumentsContract.getTreeDocumentId(expected)
        ))

    @JvmStatic
    @Throws(IOException::class)
    fun acceptGrant(context: Context, expected: Uri, result: Intent): Uri {
        val actual = result.data ?: throw IOException("No vault folder was selected.")
        if (!matches(actual, expected)) {
            throw IOException("Select the detected vault folder itself, not its parent or another folder.")
        }
        if (result.flags and ACCESS_FLAGS != ACCESS_FLAGS) {
            throw IOException("Read and write access to the vault folder is required.")
        }
        try {
            context.contentResolver.takePersistableUriPermission(actual, ACCESS_FLAGS)
        } catch (e: SecurityException) {
            throw IOException("Unable to retain vault folder access.", e)
        }
        return actual
    }

    internal fun matches(actual: Uri, expected: Uri): Boolean {
        if (actual.scheme != "content" || actual.authority != AUTHORITY ||
            actual.query != null || actual.fragment != null || !DocumentsContract.isTreeUri(actual)) return false
        // ACTION_OPEN_DOCUMENT_TREE must identify the tree root, not a document below it.
        if (actual.pathSegments.size != 2 || actual.pathSegments[0] != "tree") return false
        return try {
            DocumentsContract.getTreeDocumentId(actual) == DocumentsContract.getTreeDocumentId(expected)
        } catch (_: IllegalArgumentException) {
            false
        }
    }
}
