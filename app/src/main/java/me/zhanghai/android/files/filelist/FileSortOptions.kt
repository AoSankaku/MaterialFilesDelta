/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import me.zhanghai.android.files.compat.reversedCompat
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.provider.common.lastModifiedTimeOrNull
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.valueCompat

@Parcelize
data class FileSortOptions(
    val by: By,
    val order: Order,
    val isDirectoriesFirst: Boolean
) : Parcelable {
    fun createComparator(
        namePrioritySymbols: String = if (by == By.NAME) {
            Settings.FILE_LIST_NAME_PRIORITY_SYMBOLS.valueCompat
        } else {
            ""
        }
    ): Comparator<FileItem> {
        // Capture the symbols once so a preference edit cannot change a running sort.
        val prioritySymbols = if (by == By.NAME) parsePrioritySymbols(namePrioritySymbols)
            else emptySet()
        var comparator = compareBy<FileItem> {
            NAME_UNIMPORTANT_PREFIXES.any { prefix -> it.name.startsWith(prefix) }
        }.thenBy { it.nameCollationKey }
        when (by) {
            // Nothing to do.
            By.NAME -> {}
            By.TYPE ->
                comparator = compareBy<FileItem, String>(String.CASE_INSENSITIVE_ORDER) {
                    it.extension
                }.then(comparator)
            By.SIZE -> comparator = compareBy<FileItem> { it.attributes.size() }.then(comparator)
            By.LAST_MODIFIED ->
                comparator = compareBy<FileItem> { it.attributes.lastModifiedTimeOrNull }
                    .then(comparator)
        }
        when (order) {
            Order.ASCENDING -> {}
            Order.DESCENDING -> comparator = comparator.reversedCompat()
        }
        if (by == By.LAST_MODIFIED) {
            comparator = compareBy<FileItem> { it.attributes.lastModifiedTimeOrNull == null }
                .then(comparator)
        }
        if (prioritySymbols.isNotEmpty()) {
            // Apply this after reversing names so priority means "first" in either direction.
            val priorityComparator = compareBy<FileItem> {
                val name = it.name
                name.isEmpty() || Character.codePointAt(name, 0) !in prioritySymbols
            }
            comparator = priorityComparator.then(comparator)
        }
        if (isDirectoriesFirst) {
            val isDirectoryComparator = compareBy<FileItem> { it.attributes.isDirectory }
                .reversedCompat()
            comparator = isDirectoryComparator.then(comparator)
        }
        return comparator
    }

    companion object {
        // Same behavior as Nautilus.
        private val NAME_UNIMPORTANT_PREFIXES = listOf(".", "#")

        private fun parsePrioritySymbols(symbols: String): Set<Int> {
            val result = mutableSetOf<Int>()
            var offset = 0
            while (offset < symbols.length) {
                val symbol = Character.codePointAt(symbols, offset)
                if (!Character.isWhitespace(symbol) && !Character.isSpaceChar(symbol)) {
                    result += symbol
                }
                offset += Character.charCount(symbol)
            }
            return result
        }
    }

    enum class By {
        NAME,
        TYPE,
        SIZE,
        LAST_MODIFIED
    }

    enum class Order {
        ASCENDING,
        DESCENDING
    }
}
