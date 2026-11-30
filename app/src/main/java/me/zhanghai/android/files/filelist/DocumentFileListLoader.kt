/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.os.CancellationSignal
import android.os.SystemClock
import android.provider.DocumentsContract
import java8.nio.file.Path
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.FileItemMetadata
import me.zhanghai.android.files.file.loadFileItemMetadata
import me.zhanghai.android.files.provider.document.resolver.DocumentResolver
import java.io.IOException
import java.util.LinkedHashMap

/** Reads SAF snapshots incrementally, retaining document IDs so incomplete snapshots can upsert. */
internal class DocumentFileListLoader(private val sortOptions: FileSortOptions) {
    fun load(
        parentPath: Path,
        cancellationSignal: CancellationSignal,
        fileList: MutableList<FileItem>,
        checkActive: () -> Unit,
        onBatchProcessed: (forceProgress: Boolean) -> Unit
    ) {
        val visibleIndexesById = HashMap<String, Int>()
        val loadedDocumentsById = HashMap<String, LoadedDocument>()
        val comparator = sortOptions.createComparator()
        var batchStartedAt = SystemClock.uptimeMillis()
        val sortOrder = sortOptions.toDocumentSortOrder()

        DocumentResolver.visitChildrenSnapshots(
            parentPath as DocumentResolver.Path, sortOrder, cancellationSignal
        ) { iterator, isComplete ->
            val snapshotItemsById = LinkedHashMap<String, FileItem>()
            val batch = ArrayList<SortableDocument>(BATCH_SIZE)

            fun upsert(
                items: MutableList<FileItem>,
                indexes: MutableMap<String, Int>,
                id: String,
                item: FileItem
            ) {
                val index = indexes[id]
                if (index == null) {
                    indexes[id] = items.size
                    items += item
                } else {
                    items[index] = item
                }
            }

            fun processBatch() {
                if (batch.isEmpty()) return
                val processingBatch = batch.toMutableList()
                batch.clear()
                processingBatch.sortWith { first, second ->
                    comparator.compare(first.sortItem, second.sortItem)
                }
                for (entry in processingBatch) {
                    checkActive()
                    try {
                        val fileItem = entry.cachedItem ?: entry.metadata!!.loadFileItem()
                        if (entry.cachedItem == null) {
                            loadedDocumentsById[entry.documentId] =
                                LoadedDocument(entry.signature, fileItem)
                        }
                        snapshotItemsById[entry.documentId] = fileItem
                        upsert(fileList, visibleIndexesById, entry.documentId, fileItem)
                        onBatchProcessed(false)
                    } catch (e: IOException) {
                        e.printStackTrace()
                    }
                }
                batchStartedAt = SystemClock.uptimeMillis()
            }

            try {
                while (iterator.hasNext()) {
                    checkActive()
                    cancellationSignal.throwIfCanceled()
                    val child = iterator.next()
                    checkActive()
                    // Loading snapshots can still discover an earlier folder. Consume their
                    // rows for the resolver cache, but wait for a complete ordering to show them.
                    if (sortOptions.isDirectoriesFirst && !isComplete) continue
                    try {
                        val signature = child.toSignature()
                        val cachedItem = loadedDocumentsById[child.documentId]
                            ?.takeIf { it.signature == signature }
                            ?.fileItem
                        if (cachedItem != null) {
                            batch += SortableDocument(
                                child.documentId, signature, cachedItem, null, cachedItem
                            )
                        } else {
                            val childPath = child.path as Path
                            val metadata = childPath.loadFileItemMetadata()
                            batch += SortableDocument(
                                child.documentId, signature, metadata.toSortFileItem(), metadata, null
                            )
                        }
                    } catch (e: IOException) {
                        e.printStackTrace()
                    }
                    val now = SystemClock.uptimeMillis()
                    // A provider may ignore the sort hint. Sort the whole lightweight snapshot
                    // before classifying and publishing a stable directories-first prefix.
                    if (!sortOptions.isDirectoriesFirst &&
                        (batch.size >= BATCH_SIZE || batch.isNotEmpty() &&
                            now - batchStartedAt >= INITIAL_BATCH_DELAY_MILLIS)
                    ) {
                        processBatch()
                    }
                }
            } catch (e: DocumentResolver.ChildSnapshotInvalidatedException) {
                batch.clear()
                throw e
            } catch (e: Exception) {
                if (!cancellationSignal.isCanceled && !Thread.currentThread().isInterrupted) {
                    processBatch()
                }
                throw e
            }

            processBatch()
            if (isComplete) {
                fileList.clear()
                visibleIndexesById.clear()
                snapshotItemsById.forEach { (documentId, fileItem) ->
                    visibleIndexesById[documentId] = fileList.size
                    fileList += fileItem
                }
            } else {
                // An incomplete cursor may wait for an observer after the callback returns. Make
                // every row from that snapshot available before giving the resolver control back.
                onBatchProcessed(true)
            }
        }
    }

    private fun FileSortOptions.toDocumentSortOrder(): String {
        val sortColumn = when (by) {
            FileSortOptions.By.NAME, FileSortOptions.By.TYPE ->
                DocumentsContract.Document.COLUMN_DISPLAY_NAME
            FileSortOptions.By.SIZE -> DocumentsContract.Document.COLUMN_SIZE
            FileSortOptions.By.LAST_MODIFIED -> DocumentsContract.Document.COLUMN_LAST_MODIFIED
        }
        val direction = when (order) {
            FileSortOptions.Order.ASCENDING -> "ASC"
            FileSortOptions.Order.DESCENDING -> "DESC"
        }
        val orderBy = "$sortColumn $direction"
        return if (isDirectoriesFirst) {
            "CASE WHEN ${DocumentsContract.Document.COLUMN_MIME_TYPE} = " +
                "'${DocumentsContract.Document.MIME_TYPE_DIR}' THEN 0 ELSE 1 END ASC, $orderBy"
        } else {
            orderBy
        }
    }

    private data class SortableDocument(
        val documentId: String,
        val signature: DocumentSignature,
        val sortItem: FileItem,
        val metadata: FileItemMetadata?,
        val cachedItem: FileItem?
    )

    private data class DocumentSignature(
        val displayName: String,
        val mimeType: String?,
        val size: Long,
        val lastModifiedMillis: Long?,
        val flags: Int
    )

    private data class LoadedDocument(val signature: DocumentSignature, val fileItem: FileItem)

    private fun DocumentResolver.ChildDocument.toSignature() = DocumentSignature(
        displayName, mimeType, size, lastModifiedMillis, flags
    )

    private companion object {
        const val BATCH_SIZE = 16
        const val INITIAL_BATCH_DELAY_MILLIS = 100L
    }
}
