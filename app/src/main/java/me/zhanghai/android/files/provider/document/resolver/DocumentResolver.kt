/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.document.resolver

import android.database.ContentObserver
import android.database.Cursor
import android.database.sqlite.SQLiteException
import android.graphics.Bitmap
import android.graphics.Point
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.annotation.RequiresApi
import java8.nio.file.NoSuchFileException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import me.zhanghai.android.files.app.contentResolver
import me.zhanghai.android.files.compat.DocumentsContractCompat
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.provider.common.copyTo
import me.zhanghai.android.files.provider.content.resolver.Resolver
import me.zhanghai.android.files.provider.content.resolver.ResolverException
import me.zhanghai.android.files.provider.content.resolver.getInt
import me.zhanghai.android.files.provider.content.resolver.getLong
import me.zhanghai.android.files.provider.content.resolver.getString
import me.zhanghai.android.files.provider.content.resolver.moveToFirstOrThrow
import me.zhanghai.android.files.provider.content.resolver.requireString
import me.zhanghai.android.files.util.AbstractLocalCursor
import me.zhanghai.android.files.util.closeSafe
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections
import java.util.HashMap
import java.util.LinkedHashSet
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.coroutines.resume

object DocumentResolver {
    // @see com.android.shell.BugreportStorageProvider#AUTHORITY
    private const val BUGREPORT_STORAGE_PROVIDER_AUTHORITY = "com.android.shell.documents"
    // @see com.android.mtp.MtpDocumentsProvider#AUTHORITY
    private const val MTP_DOCUMENTS_PROVIDER_AUTHORITY = "com.android.mtp.documents"

    private val LOCAL_AUTHORITIES = setOf(
        BUGREPORT_STORAGE_PROVIDER_AUTHORITY,
        DocumentsContractCompat.EXTERNAL_STORAGE_PROVIDER_AUTHORITY,
        MTP_DOCUMENTS_PROVIDER_AUTHORITY
    )
    private val COPY_UNSUPPORTED_AUTHORITIES = setOf(
        BUGREPORT_STORAGE_PROVIDER_AUTHORITY,
        DocumentsContractCompat.EXTERNAL_STORAGE_PROVIDER_AUTHORITY,
        MTP_DOCUMENTS_PROVIDER_AUTHORITY
    )
    private val MOVE_UNSUPPORTED_AUTHORITIES = setOf(
        MTP_DOCUMENTS_PROVIDER_AUTHORITY
    )
    private val REMOVE_UNSUPPORTED_AUTHORITIES = setOf(
        BUGREPORT_STORAGE_PROVIDER_AUTHORITY,
        DocumentsContractCompat.EXTERNAL_STORAGE_PROVIDER_AUTHORITY,
        MTP_DOCUMENTS_PROVIDER_AUTHORITY
    )

    private val pathDocumentIdCache = Collections.synchronizedMap(WeakHashMap<Path, String>())

    private val directoryCursorCache = Collections.synchronizedMap(WeakHashMap<Path, Cursor>())

    private val cacheLock = Any()

    private var cacheMutationEpoch = 0L

    private data class CachedDocumentKey(
        val treeUri: Uri,
        val parentPath: Path,
        val documentId: String
    )

    private class CachedPathReference(
        path: Path,
        val key: CachedDocumentKey,
        queue: ReferenceQueue<Path>
    ) : WeakReference<Path>(path, queue)

    private val pathByParentAndDocumentId = HashMap<CachedDocumentKey, CachedPathReference>()

    private val cachedPathReferenceQueue = ReferenceQueue<Path>()

    @Throws(ResolverException::class)
    fun checkExistence(path: Path) {
        // Prevent cache from interfering with our check. Cache will be added again if
        // queryDocumentId() succeeds.
        synchronized(cacheLock) {
            purgeClearedPathReferences()
            pathDocumentIdCache.remove(path)?.let { removeCachedPathReference(path, it) }
        }
        queryDocumentId(path)
    }

    @Throws(ResolverException::class)
    fun copy(
        sourcePath: Path,
        targetPath: Path,
        intervalMillis: Long,
        listener: ((Long) -> Unit)?
    ): Uri {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
            && sourcePath.hasSameAuthority(targetPath) && !sourcePath.isCopyUnsupported) {
            copyApi24(sourcePath, targetPath, intervalMillis, listener)
        } else {
            copyManually(sourcePath, targetPath, intervalMillis, listener)
        }
    }

    private val Path.isCopyUnsupported: Boolean
        get() = treeUri.authority in COPY_UNSUPPORTED_AUTHORITIES

    @RequiresApi(Build.VERSION_CODES.N)
    @Throws(ResolverException::class)
    private fun copyApi24(
        sourcePath: Path,
        targetPath: Path,
        intervalMillis: Long,
        listener: ((Long) -> Unit)?
    ): Uri {
        val sourceUri = getDocumentUri(sourcePath)
        val targetParentUri = getDocumentUri(targetPath.requireParent())
        val copiedTargetUri = try {
            // This doesn't support progress interval millis and interruption.
            DocumentsContract.copyDocument(contentResolver, sourceUri, targetParentUri)
        } catch (e: UnsupportedOperationException) {
            // Ignored.
            return copyManually(sourcePath, targetPath, intervalMillis, listener)
        } catch (e: Exception) {
            throw ResolverException(e)
        } ?: throw ResolverException(
            "DocumentsContract.copyDocument() with $sourceUri and $targetParentUri returned null"
        )
        val sourceDisplayName = sourcePath.displayName
        val targetDisplayName = targetPath.displayName
        if (sourceDisplayName == targetDisplayName) {
            listener?.invokeWithSize(copiedTargetUri)
            return copiedTargetUri
        }
        val renamedTargetUri = try {
            rename(copiedTargetUri, targetDisplayName!!)
        } catch (e: ResolverException) {
            try {
                remove(copiedTargetUri, targetParentUri)
            } catch (e2: ResolverException) {
                e.addSuppressed(e2)
            }
            throw e
        }
        listener?.invokeWithSize(renamedTargetUri)
        return renamedTargetUri
    }

    @Throws(ResolverException::class)
    private fun copyManually(
        sourcePath: Path,
        targetPath: Path,
        intervalMillis: Long,
        listener: ((Long) -> Unit)?
    ): Uri {
        val sourceUri = getDocumentUri(sourcePath)
        val mimeType = try {
            getMimeType(sourceUri)
        } catch (e: ResolverException) {
            e.printStackTrace()
            null
        } ?: MimeType.GENERIC.value
        if (mimeType == MimeType.DIRECTORY.value) {
            return create(targetPath, MimeType.DIRECTORY.value)
        }
        val targetUri = create(targetPath, mimeType)
        try {
            Resolver.openInputStream(sourceUri, "r").use { inputStream ->
                Resolver.openOutputStream(targetUri, "wt").use { outputStream ->
                    inputStream.copyTo(outputStream, intervalMillis, listener)
                }
            }
        } catch (e: IOException) {
            val targetParentPath = targetPath.parent
            if (targetParentPath != null) {
                try {
                    val targetParentUri = getDocumentUri(targetParentPath)
                    remove(targetUri, targetParentUri)
                } catch (e2: ResolverException) {
                    e.addSuppressed(e2)
                }
            }
            throw ResolverException(e)
        }
        return targetUri
    }

    @Throws(ResolverException::class)
    fun create(path: Path, mimeType: String): Uri {
        val parentUri = getDocumentUri(path.requireParent())
        // The display name might have been changed so we cannot add the new URI to cache.
        return try {
            DocumentsContract.createDocument(
                contentResolver, parentUri, mimeType, path.displayName!!
            )
        } catch (e: Exception) {
            throw ResolverException(e)
        } ?: throw ResolverException(
            "DocumentsContract.createDocument() with $parentUri returned null"
        )
    }

    @Deprecated("", ReplaceWith("remove(path)"))
    @Throws(ResolverException::class)
    fun delete(path: Path) {
        val uri = getDocumentUri(path)
        // Always remove the path from cache, in case a deletion actually succeeded despite
        // exception being thrown.
        invalidatePathCaches(path)
        @Suppress("DEPRECATION")
        delete(uri)
    }

    @Deprecated("", ReplaceWith("remove(uri)"))
    @Throws(ResolverException::class)
    fun delete(uri: Uri) {
        val deleted = try {
            DocumentsContract.deleteDocument(contentResolver, uri)
        } catch (e: Exception) {
            throw ResolverException(e)
        }
        if (!deleted) {
            throw ResolverException("DocumentsContract.deleteDocument() with $uri returned false")
        }
    }

    fun exists(path: Path): Boolean =
        try {
            checkExistence(path)
            true
        } catch (e: ResolverException) {
            false
        }

    @Throws(ResolverException::class)
    fun getMimeType(path: Path): String? {
        val uri = getDocumentUri(path)
        return getMimeType(uri)
    }

    @Throws(ResolverException::class)
    fun getMimeType(uri: Uri): String? =
        query(uri, arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE), null).use { cursor ->
            cursor.moveToFirstOrThrow()
            cursor.getString(DocumentsContract.Document.COLUMN_MIME_TYPE)
        }?.takeIf { it.isNotEmpty() && it != MimeType.GENERIC.value }

    @Throws(ResolverException::class)
    fun getSize(path: Path): Long? {
        val uri = getDocumentUri(path)
        return getSize(uri)
    }

    @Throws(ResolverException::class)
    fun getSize(uri: Uri): Long? =
        query(uri, arrayOf(DocumentsContract.Document.COLUMN_SIZE), null).use { cursor ->
            cursor.moveToFirstOrThrow()
            cursor.getLong(DocumentsContract.Document.COLUMN_SIZE)
        }

    @Throws(ResolverException::class)
    fun getThumbnail(path: Path, width: Int, height: Int, signal: CancellationSignal): Bitmap? {
        val uri = getDocumentUri(path)
        return try {
            DocumentsContract.getDocumentThumbnail(
                contentResolver, uri, Point(width, height), signal
            )
        } catch (e: Exception) {
            throw ResolverException(e)
        }
    }

    fun isLocal(path: Path): Boolean {
        val authority = path.treeUri.authority
        return authority in LOCAL_AUTHORITIES
    }

    @Throws(ResolverException::class)
    fun move(
        sourcePath: Path,
        targetPath: Path,
        moveOnly: Boolean,
        intervalMillis: Long,
        listener: ((Long) -> Unit)?
    ): Uri {
        val sourceParentPath = sourcePath.requireParent()
        val targetParentPath = targetPath.requireParent()
        if (sourceParentPath == targetParentPath) {
            return rename(sourcePath, targetPath.displayName!!)
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
            && sourcePath.hasSameAuthority(targetPath) && !sourcePath.isMoveUnsupported) {
            moveApi24(sourcePath, targetPath, moveOnly, intervalMillis, listener)
        } else {
            if (moveOnly) {
                // @see DocumentsProvider.moveDocument(String, String, String)
                throw ResolverException(UnsupportedOperationException("Move not supported"))
            }
            moveByCopy(sourcePath, targetPath, intervalMillis, listener)
        }
    }

    private fun Path.hasSameAuthority(other: Path): Boolean =
        treeUri.authority == other.treeUri.authority

    private val Path.isMoveUnsupported: Boolean
        get() = treeUri.authority in MOVE_UNSUPPORTED_AUTHORITIES

    @RequiresApi(Build.VERSION_CODES.N)
    @Throws(ResolverException::class)
    private fun moveApi24(
        sourcePath: Path,
        targetPath: Path,
        moveOnly: Boolean,
        intervalMillis: Long,
        listener: ((Long) -> Unit)?
    ): Uri {
        val sourceParentUri = getDocumentUri(sourcePath.requireParent())
        val sourceUri = getDocumentUri(sourcePath)
        val targetParentUri = getDocumentUri(targetPath.requireParent())
        val movedTargetUri = try {
            // This doesn't support progress interval millis and interruption.
            DocumentsContract.moveDocument(
                contentResolver, sourceUri, sourceParentUri, targetParentUri
            )
        } catch (e: UnsupportedOperationException) {
            if (moveOnly) {
                throw ResolverException(e)
            }
            return moveByCopy(sourcePath, targetPath, intervalMillis, listener)
        } catch (e: Exception) {
            throw ResolverException(e)
        } ?: throw ResolverException(
            "DocumentsContract.moveDocument() with $sourceUri and $targetParentUri returned null"
        )
        val sourceDisplayName = sourcePath.displayName
        val targetDisplayName = targetPath.displayName
        if (sourceDisplayName == targetDisplayName) {
            listener?.invokeWithSize(movedTargetUri)
            return movedTargetUri
        }
        val renamedTargetUri = rename(movedTargetUri, targetDisplayName!!)
        listener?.invokeWithSize(renamedTargetUri)
        return renamedTargetUri
    }

    private fun ((Long) -> Unit).invokeWithSize(uri: Uri) {
        val size = try {
            getSize(uri)
        } catch (e: ResolverException) {
            e.printStackTrace()
            return
        } ?: return
        this(size)
    }

    @Throws(ResolverException::class)
    private fun moveByCopy(
        sourcePath: Path,
        targetPath: Path,
        intervalMillis: Long,
        listener: ((Long) -> Unit)?
    ): Uri {
        val targetUri = copy(sourcePath, targetPath, intervalMillis, listener)
        try {
            val sourceUri = getDocumentUri(sourcePath)
            val sourceParentUri = getDocumentUri(sourcePath.requireParent())
            remove(sourceUri, sourceParentUri)
        } catch (e: ResolverException) {
            if (e.toFileSystemException(sourcePath.toString()) !is NoSuchFileException) {
                try {
                    val targetParentUri = getDocumentUri(targetPath.requireParent())
                    remove(targetUri, targetParentUri)
                } catch (e2: ResolverException) {
                    e.addSuppressed(e2)
                }
            }
            throw e
        }
        return targetUri
    }

    @Throws(ResolverException::class)
    fun openInputStream(path: Path, mode: String): InputStream {
        val uri = getDocumentUri(path)
        return Resolver.openInputStream(uri, mode)
    }

    @Throws(ResolverException::class)
    fun openOutputStream(path: Path, mode: String): OutputStream {
        val uri = getDocumentUri(path)
        return Resolver.openOutputStream(uri, mode)
    }

    @Throws(ResolverException::class)
    fun openParcelFileDescriptor(
        path: Path,
        mode: String
    ): ParcelFileDescriptor {
        val uri = getDocumentUri(path)
        return Resolver.openParcelFileDescriptor(uri, mode)
    }

    internal data class ChildDocument(
        val path: Path,
        val documentId: String,
        val displayName: String,
        val mimeType: String?,
        val size: Long,
        val lastModifiedMillis: Long,
        val flags: Int
    )

    internal class ChildSnapshotInvalidatedException : RuntimeException()

    /** Visits directory snapshots as providers load them, without first materializing all paths. */
    @Throws(ResolverException::class)
    internal fun visitChildrenSnapshots(
        parentPath: Path,
        sortOrder: String?,
        cancellationSignal: CancellationSignal,
        visitor: (Iterator<ChildDocument>, Boolean) -> Unit
    ) {
        cancellationSignal.throwIfCanceled()
        val parentDocumentId = queryDocumentId(parentPath)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            parentPath.treeUri, parentDocumentId
        )
        val bareChildrenUri = DocumentsContract.buildChildDocumentsUri(
            parentPath.treeUri.authority!!, parentDocumentId
        )
        val changeWaiter = ContentChangeWaiter(
            listOf(childrenUri, bareChildrenUri), cancellationSignal
        )
        try {
            while (true) {
                cancellationSignal.throwIfCanceled()
                val cacheEpoch = getCacheMutationEpoch()
                val cursor = queryChildrenSnapshot(childrenUri, sortOrder, cancellationSignal)
                var isSnapshotInvalidated = false
                try {
                    changeWaiter.observeCursor(cursor)
                    val isComplete = !cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING)
                    try {
                        visitor(
                            cursor.toChildDocumentIterator(parentPath, cacheEpoch, cancellationSignal),
                            isComplete
                        )
                    } catch (ignored: ChildSnapshotInvalidatedException) {
                        isSnapshotInvalidated = true
                    }
                    if (getCacheMutationEpoch() != cacheEpoch) isSnapshotInvalidated = true
                    if (!isSnapshotInvalidated && isComplete) return
                    if (!isSnapshotInvalidated) changeWaiter.awaitChange()
                } finally {
                    try {
                        changeWaiter.unobserveCursor(cursor)
                    } finally {
                        cursor.closeSafe()
                    }
                }
            }
        } finally {
            changeWaiter.close()
        }
    }

    @Throws(ResolverException::class)
    fun queryChildren(parentPath: Path): List<Path> {
        val epoch = getCacheMutationEpoch()
        val parentDocumentId = queryDocumentId(parentPath)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            parentPath.treeUri, parentDocumentId
        )
        while (true) {
            // A null projection means all supported columns should be included according to
            // [DocumentsProvider.queryChildDocuments]. This is fine for functionality and
            // performance as DocumentsProviderHelper in DocumentsUI is doing the same thing.
            query(childrenUri, null, null).use { cursor ->
                if (cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING)) {
                    cursor.waitUntilChanged()
                    return@use
                }
                val childrenPaths = mutableListOf<Path>()
                while (cursor.moveToNext()) {
                    val childDocumentId = cursor.requireString(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID
                    )
                    val childDisplayName = cursor.requireString(
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME
                    )
                    val childPath = parentPath.resolve(childDisplayName)
                    cacheChildDocument(
                        childPath, childDocumentId, cursor.toRowCursor(), epoch
                    )
                    childrenPaths += childPath
                }
                return childrenPaths
            }
        }
    }

    @Throws(ResolverException::class)
    fun queryDocument(path: Path, uri: Uri): Cursor {
        synchronized(cacheLock) { directoryCursorCache.remove(path) }?.let { return it }
        // A null projection means all supported columns should be included according to
        // [DocumentsProvider.queryDocument]. This is fine for functionality and performance as
        // DocumentsProviderHelper in DocumentsUI is doing the same thing.
        return query(uri, null, null)
    }

    @Throws(ResolverException::class)
    fun remove(path: Path) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !isRemoveUnsupported(path)) {
            removeApi24(path)
        } else {
            @Suppress("DEPRECATION")
            delete(path)
        }
    }

    @Throws(ResolverException::class)
    fun remove(uri: Uri, parentUri: Uri) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !isRemoveUnsupported(uri)) {
            removeApi24(uri, parentUri)
        } else {
            delete(uri)
        }
    }

    private fun isRemoveUnsupported(path: Path): Boolean = isRemoveUnsupported(path.treeUri)

    private fun isRemoveUnsupported(uri: Uri): Boolean =
        uri.authority in REMOVE_UNSUPPORTED_AUTHORITIES

    @RequiresApi(Build.VERSION_CODES.N)
    @Throws(ResolverException::class)
    private fun removeApi24(path: Path) {
        val uri = getDocumentUri(path)
        val parentUri = getDocumentUri(path.requireParent())
        // Always remove the path from cache, in case a removal actually succeeded despite exception
        // being thrown.
        invalidatePathCaches(path)
        removeApi24(uri, parentUri)
    }

    @RequiresApi(Build.VERSION_CODES.N)
    @Throws(ResolverException::class)
    private fun removeApi24(uri: Uri, parentUri: Uri) {
        val removed = try {
            DocumentsContract.removeDocument(contentResolver, uri, parentUri)
        } catch (e: UnsupportedOperationException) {
            // Ignored.
            @Suppress("DEPRECATION")
            delete(uri)
            return
        } catch (e: Exception) {
            throw ResolverException(e)
        }
        if (!removed) {
            throw ResolverException("DocumentsContract.removeDocument() $uri returned false")
        }
    }

    @Throws(ResolverException::class)
    fun rename(path: Path, displayName: String): Uri {
        val uri = getDocumentUri(path)
        // Always remove the path from cache, in case a rename actually succeeded despite exception
        // being thrown.
        invalidatePathCaches(path)
        return rename(uri, displayName)
    }

    @Throws(ResolverException::class)
    fun rename(uri: Uri, displayName: String): Uri =
        try {
            DocumentsContract.renameDocument(contentResolver, uri, displayName)
        } catch (e: Exception) {
            throw ResolverException(e)
        } ?: throw ResolverException(
            "DocumentsContract.renameDocument() with $uri and $displayName returned null"
        )

    @Throws(ResolverException::class)
    fun getDocumentUri(path: Path): Uri {
        val documentId = queryDocumentId(path)
        return DocumentsContract.buildDocumentUriUsingTree(path.treeUri, documentId)
    }

    @Throws(ResolverException::class)
    fun getDocumentChildrenUri(path: Path): Uri {
        val documentId = queryDocumentId(path)
        return DocumentsContract.buildChildDocumentsUriUsingTree(path.treeUri, documentId)
    }

    @Throws(ResolverException::class)
    private fun queryDocumentId(path: Path): String {
        val cacheEpoch = getCacheMutationEpoch()
        getCachedDocumentId(path)?.let { return it }
        val parentPath = path.parent
        val treeUri = path.treeUri
        val documentId = if (parentPath != null) {
            queryChildDocumentId(parentPath, path.displayName!!, treeUri, cacheEpoch)
        } else {
            // TODO: kotlinc: Type mismatch: inferred type is String? but String was expected
            //DocumentsContract.getTreeDocumentId(treeUri)
            DocumentsContract.getTreeDocumentId(treeUri)!!
        }
        cacheDocumentId(path, documentId, cacheEpoch)
        return documentId
    }

    @Throws(ResolverException::class)
    private fun queryChildDocumentId(
        parentPath: Path,
        displayName: String,
        treeUri: Uri,
        cacheEpoch: Long
    ): String {
        val parentDocumentId = queryDocumentId(parentPath)
        if (treeUri.authority == DocumentsContractCompat.EXTERNAL_STORAGE_PROVIDER_AUTHORITY) {
            queryExternalStorageChildDocumentId(
                parentPath, parentDocumentId, displayName, treeUri, cacheEpoch
            )?.let { return it }
        }
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri, parentDocumentId
        )
        val bareChildrenUri = DocumentsContract.buildChildDocumentsUri(
            treeUri.authority!!, parentDocumentId
        )
        val changeWaiter = ContentChangeWaiter(listOf(childrenUri, bareChildrenUri), null)
        try {
            while (true) {
                val cursor = query(
                    childrenUri, arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME
                    ), null
                )
                try {
                    changeWaiter.observeCursor(cursor)
                    val isComplete = !cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING)
                    while (cursor.moveToNext()) {
                        val childDocumentId = cursor.requireString(
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID
                        )
                        val childDisplayName = cursor.requireString(
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME
                        )
                        val childPath = parentPath.resolve(childDisplayName)
                        cacheDocumentId(childPath, childDocumentId, cacheEpoch)
                        if (childDisplayName == displayName) {
                            return childDocumentId
                        }
                    }
                    if (!isComplete) changeWaiter.awaitChange()
                    if (isComplete) break
                } finally {
                    try {
                        changeWaiter.unobserveCursor(cursor)
                    } finally {
                        cursor.closeSafe()
                    }
                }
            }
        } finally {
            changeWaiter.close()
        }
        throw ResolverException(
            FileNotFoundException("Cannot find document ID for ${parentPath.resolve(displayName)}")
        )
    }

    @Throws(ResolverException::class)
    private fun queryExternalStorageChildDocumentId(
        parentPath: Path,
        parentDocumentId: String,
        displayName: String,
        treeUri: Uri,
        cacheEpoch: Long
    ): String? {
        val volumeSeparatorIndex = parentDocumentId.indexOf(':')
        if (volumeSeparatorIndex == -1) return null
        val childDocumentId = when {
            volumeSeparatorIndex == parentDocumentId.lastIndex -> "$parentDocumentId$displayName"
            else -> "$parentDocumentId/$displayName"
        }
        val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childDocumentId)
        try {
            query(childUri, arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME
                ), null
            ).use { cursor ->
                if (!cursor.moveToNext()) {
                    throw ResolverException(
                        FileNotFoundException(
                            "Cannot find document ID for ${parentPath.resolve(displayName)}"
                        )
                    )
                }
                val returnedId = cursor.requireString(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID
                )
                val returnedName = cursor.requireString(
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME
                )
                if (returnedId != childDocumentId || returnedName != displayName) {
                    throw ResolverException(
                        FileNotFoundException(
                            "Cannot find document ID for ${parentPath.resolve(displayName)}"
                        )
                    )
                }
            }
        } catch (e: ResolverException) {
            if (e.cause is UnsupportedOperationException || e.cause is IllegalArgumentException) {
                return null
            }
            throw e
        } catch (e: UnsupportedOperationException) {
            return null
        } catch (e: IllegalArgumentException) {
            return null
        }
        cacheDocumentId(parentPath.resolve(displayName), childDocumentId, cacheEpoch)
        return childDocumentId
    }

    @Throws(ResolverException::class)
    fun query(
        uri: Uri,
        projection: Array<out String?>?,
        sortOrder: String?,
        cancellationSignal: CancellationSignal? = null
    ): Cursor {
        // DocumentsProvider doesn't support selection and selectionArgs.
        var cursor = Resolver.query(uri, projection, null, null, sortOrder, cancellationSignal)
        cursor = ExternalStorageProviderHacks.transformQueryResult(uri, cursor)
        return cursor
    }

    @Throws(ResolverException::class)
    private fun queryChildrenSnapshot(
        childrenUri: Uri,
        sortOrder: String?,
        cancellationSignal: CancellationSignal
    ): Cursor {
        if (sortOrder == null) return query(childrenUri, null, null, cancellationSignal)
        return try {
            query(childrenUri, null, sortOrder, cancellationSignal)
        } catch (e: ResolverException) {
            if (!e.isSortOrderRejected()) throw e
            val simpleSortOrder = sortOrder.removeDirectoriesFirstSortPrefix()
            if (simpleSortOrder == null) {
                query(childrenUri, null, null, cancellationSignal)
            } else {
                try {
                    query(childrenUri, null, simpleSortOrder, cancellationSignal)
                } catch (simpleSortException: ResolverException) {
                    if (!simpleSortException.isSortOrderRejected()) throw simpleSortException
                    query(childrenUri, null, null, cancellationSignal)
                }
            }
        }
    }

    private fun ResolverException.isSortOrderRejected(): Boolean =
        cause is IllegalArgumentException || cause is UnsupportedOperationException ||
            cause is SQLiteException

    private fun String.removeDirectoriesFirstSortPrefix(): String? {
        val prefix = "CASE WHEN ${DocumentsContract.Document.COLUMN_MIME_TYPE} = " +
            "'${DocumentsContract.Document.MIME_TYPE_DIR}' THEN 0 ELSE 1 END ASC, "
        return takeIf { startsWith(prefix) }
            ?.substring(prefix.length)
            ?.takeIf { it.isNotEmpty() }
    }

    private fun Cursor.toChildDocumentIterator(
        parentPath: Path,
        cacheEpoch: Long,
        cancellationSignal: CancellationSignal
    ): Iterator<ChildDocument> = object : Iterator<ChildDocument> {
        private var hasComputedNext = false
        private var hasNextValue = false

        override fun hasNext(): Boolean {
            cancellationSignal.throwIfCanceled()
            if (!hasComputedNext) {
                hasNextValue = moveToNext()
                hasComputedNext = true
                if (!hasNextValue && getCacheMutationEpoch() != cacheEpoch) {
                    throw ChildSnapshotInvalidatedException()
                }
            }
            return hasNextValue
        }

        override fun next(): ChildDocument {
            if (!hasNext()) throw NoSuchElementException()
            hasComputedNext = false
            val documentId = requireString(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val displayName = requireString(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val childPath = parentPath.resolve(displayName)
            val mimeType = getString(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val size = getLong(DocumentsContract.Document.COLUMN_SIZE) ?: 0L
            val lastModifiedMillis = getLong(
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            ) ?: 0L
            val flags = getInt(DocumentsContract.Document.COLUMN_FLAGS) ?: 0
            if (!cacheChildDocument(childPath, documentId, toRowCursor(), cacheEpoch)) {
                throw ChildSnapshotInvalidatedException()
            }
            return ChildDocument(
                childPath, documentId, displayName, mimeType, size, lastModifiedMillis, flags
            )
        }
    }

    private fun getCacheMutationEpoch(): Long = synchronized(cacheLock) {
        purgeClearedPathReferences()
        cacheMutationEpoch
    }

    private fun getCachedDocumentId(path: Path): String? = synchronized(cacheLock) {
        purgeClearedPathReferences()
        pathDocumentIdCache[path]
    }

    private fun cacheDocumentId(path: Path, documentId: String, expectedEpoch: Long) {
        cacheDocument(path, documentId, null, expectedEpoch)
    }

    private fun cacheChildDocument(
        path: Path,
        documentId: String,
        rowCursor: Cursor,
        expectedEpoch: Long
    ): Boolean = cacheDocument(path, documentId, rowCursor, expectedEpoch)

    private fun cacheDocument(
        path: Path,
        documentId: String,
        rowCursor: Cursor?,
        expectedEpoch: Long
    ): Boolean {
        val cursorsToClose = mutableListOf<Cursor>()
        val cached = synchronized(cacheLock) {
            purgeClearedPathReferences()
            if (cacheMutationEpoch != expectedEpoch) {
                rowCursor?.let(cursorsToClose::add)
                false
            } else {
                removeRenamedPath(path, documentId, cursorsToClose)
                val previousDocumentId = pathDocumentIdCache.put(path, documentId)
                if (previousDocumentId != null && previousDocumentId != documentId) {
                    removeCachedPathReference(path, previousDocumentId)
                    directoryCursorCache.remove(path)?.let(cursorsToClose::add)
                }
                if (rowCursor != null) {
                    directoryCursorCache.put(path, rowCursor)?.let(cursorsToClose::add)
                }
                updateCachedPathReference(path, documentId)
                true
            }
        }
        cursorsToClose.forEach { it.closeSafe() }
        return cached
    }

    private fun removeRenamedPath(path: Path, documentId: String, cursorsToClose: MutableList<Cursor>) {
        val parentPath = path.parent ?: return
        val key = CachedDocumentKey(path.treeUri, parentPath, documentId)
        val expectedReference = pathByParentAndDocumentId[key] ?: return
        val renamedPath = expectedReference.get() ?: return
        if (renamedPath == path || renamedPath.treeUri != path.treeUri ||
            renamedPath.parent != parentPath || renamedPath.displayName == path.displayName
        ) {
            return
        }
        val expectedRow = directoryCursorCache[renamedPath]
        if (pathByParentAndDocumentId[key] === expectedReference &&
            pathDocumentIdCache[renamedPath] == documentId &&
            directoryCursorCache[renamedPath] === expectedRow
        ) {
            pathDocumentIdCache.remove(renamedPath)
            if (directoryCursorCache[renamedPath] === expectedRow) {
                directoryCursorCache.remove(renamedPath)?.let(cursorsToClose::add)
            }
            removeCachedPathReference(renamedPath, documentId)
        }
    }

    private fun updateCachedPathReference(path: Path, documentId: String) {
        val parentPath = path.parent ?: return
        val key = CachedDocumentKey(path.treeUri, parentPath, documentId)
        if (pathByParentAndDocumentId[key]?.get() == path) return
        pathByParentAndDocumentId[key] = CachedPathReference(path, key, cachedPathReferenceQueue)
    }

    private fun removeCachedPathReference(path: Path, documentId: String) {
        val parentPath = path.parent ?: return
        val key = CachedDocumentKey(path.treeUri, parentPath, documentId)
        val reference = pathByParentAndDocumentId[key]
        if (reference?.get() == path && pathByParentAndDocumentId[key] === reference) {
            pathByParentAndDocumentId.remove(key)
        }
    }

    private fun purgeClearedPathReferences() {
        while (true) {
            val reference = cachedPathReferenceQueue.poll() as? CachedPathReference ?: return
            if (pathByParentAndDocumentId[reference.key] === reference) {
                pathByParentAndDocumentId.remove(reference.key)
            }
        }
    }

    private fun invalidatePathCaches(path: Path) {
        val cursor = synchronized(cacheLock) {
            purgeClearedPathReferences()
            ++cacheMutationEpoch
            pathDocumentIdCache.remove(path)?.let { removeCachedPathReference(path, it) }
            directoryCursorCache.remove(path)
        }
        cursor?.closeSafe()
    }

    @Throws(ResolverException::class)
    private fun Path.requireParent(): Path =
        parent ?: throw ResolverException("Path.getParent() with $this returned null")

    interface Path {
        val treeUri: Uri
        val displayName: String?
        val parent: Path?
        fun resolve(other: String): Path
    }

    @Throws(ResolverException::class)
    private fun Cursor.waitUntilChanged() {
        try {
            runBlocking {
                suspendCancellableCoroutine<Unit> { continuation ->
                    val observer = object : ContentObserver(null) {
                        override fun onChange(selfChange: Boolean) {
                            unregisterContentObserver(this)
                            continuation.resume(Unit)
                        }
                    }
                    registerContentObserver(observer)
                    continuation.invokeOnCancellation {
                        try {
                            unregisterContentObserver(observer)
                        // This may be invoked when continuation is resumed but still cancelled
                        // while waiting to be dispatched.
                        } catch (ignored: IllegalStateException) {}
                    }
                }
            }
        } catch (e: InterruptedException) {
            throw ResolverException(e)
        }
    }

    private class ContentChangeWaiter(
        uris: Collection<Uri>,
        private val cancellationSignal: CancellationSignal?
    ) : AutoCloseable {
        private val lock = Object()
        private val registeredUris = LinkedHashSet<Uri>()
        private val observedCursors = LinkedHashSet<Cursor>()
        private var hasChanged = false
        private var isClosed = false
        private val observer = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean) {
                synchronized(lock) {
                    hasChanged = true
                    lock.notifyAll()
                }
            }
        }

        init {
            try {
                uris.forEach(::registerUri)
            } catch (e: ResolverException) {
                close()
                throw e
            }
        }

        fun observeCursor(cursor: Cursor) {
            synchronized(lock) {
                if (isClosed || !observedCursors.add(cursor)) return
                try {
                    cursor.registerContentObserver(observer)
                } catch (e: Exception) {
                    try {
                        cursor.unregisterContentObserver(observer)
                    } catch (ignored: Exception) {
                    } finally {
                        observedCursors.remove(cursor)
                    }
                    throw ResolverException(e)
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                cursor.notificationUri?.let(::registerUri)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                cursor.notificationUris?.forEach(::registerUri)
            }
        }

        fun unobserveCursor(cursor: Cursor) {
            synchronized(lock) {
                if (cursor in observedCursors) {
                    cursor.unregisterContentObserver(observer)
                    observedCursors.remove(cursor)
                }
            }
        }

        private fun registerUri(uri: Uri) {
            synchronized(lock) {
                if (isClosed || !registeredUris.add(uri)) return
                try {
                    contentResolver.registerContentObserver(uri, true, observer)
                } catch (e: Exception) {
                    registeredUris.remove(uri)
                    throw ResolverException(e)
                }
            }
        }

        @Throws(ResolverException::class)
        fun awaitChange() {
            cancellationSignal?.setOnCancelListener { wake() }
            try {
                synchronized(lock) {
                    while (!hasChanged && cancellationSignal?.isCanceled != true) {
                        lock.wait()
                    }
                    hasChanged = false
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw ResolverException(e)
            } finally {
                cancellationSignal?.setOnCancelListener(null)
            }
            cancellationSignal?.throwIfCanceled()
        }

        private fun wake() {
            synchronized(lock) { lock.notifyAll() }
        }

        override fun close() {
            synchronized(lock) {
                if (isClosed) return
                isClosed = true
                observedCursors.forEach { cursor ->
                    try {
                        cursor.unregisterContentObserver(observer)
                    } catch (ignored: Exception) {
                    }
                }
                observedCursors.clear()
                registeredUris.clear()
            }
            contentResolver.unregisterContentObserver(observer)
        }
    }

    private fun Cursor.toRowCursor(): Cursor {
        val columnNames = columnNames
        val rowValues = Array<Any?>(columnNames.size) {
            when (val type = getType(it)) {
                Cursor.FIELD_TYPE_NULL -> null
                Cursor.FIELD_TYPE_INTEGER -> getLong(it)
                Cursor.FIELD_TYPE_FLOAT -> getDouble(it)
                Cursor.FIELD_TYPE_STRING -> getString(it)
                Cursor.FIELD_TYPE_BLOB -> getBlob(it)
                else -> throw ResolverException("Unknown cursor column type $type")
            }
        }
        return RowCursor(columnNames, rowValues)
    }

    private class RowCursor(
        private val columnNames: Array<String>,
        private val rowValues: Array<Any?>
    ) : AbstractLocalCursor() {
        override fun getCount(): Int = 1

        override fun getColumnNames(): Array<String> = columnNames

        override fun getObject(columnIndex: Int): Any? = rowValues[columnIndex]
    }
}
