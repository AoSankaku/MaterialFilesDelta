/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.storageanalysis

import kotlin.math.max
import kotlin.math.min

/** Rectangle in normalized, top-left-origin coordinates. */
data class TreemapRect(val left: Double, val top: Double, val right: Double, val bottom: Double) {
    val width: Double get() = max(0.0, right - left)
    val height: Double get() = max(0.0, bottom - top)
    val area: Double get() = width * height

    fun contains(x: Double, y: Double): Boolean =
        x >= left && x <= right && y >= top && y <= bottom
}

data class TreemapItem<T>(val value: T, val weight: Long)
data class TreemapTile<T>(val value: T, val rect: TreemapRect)

/** Squarified treemap layout. Zero-sized items are omitted. */
object TreemapLayout {
    fun <T> layout(
        items: List<TreemapItem<T>>,
        width: Double = 1.0,
        height: Double = 1.0
    ): List<TreemapTile<T>> {
        if (width <= 0.0 || height <= 0.0) return emptyList()
        val sorted = items.filter { it.weight > 0L }.sortedByDescending { it.weight }
        val total = sorted.sumOf { it.weight.toDouble() }
        if (total <= 0.0) return emptyList()
        val remaining = sorted.map { it to (width * height * it.weight / total) }
        val result = ArrayList<TreemapTile<T>>(remaining.size)
        var rest = TreemapRect(0.0, 0.0, width, height)
        var index = 0
        val row = ArrayList<Pair<TreemapItem<T>, Double>>()
        while (index < remaining.size) {
            val candidate = remaining[index]
            val side = min(rest.width, rest.height)
            if (row.isEmpty() || worst(row + candidate, side) <= worst(row, side)) {
                row += candidate
                index++
            } else {
                rest = placeRow(row, rest, result)
                row.clear()
            }
        }
        if (row.isNotEmpty()) placeRow(row, rest, result)
        return result
    }

    private fun <T> worst(row: List<Pair<TreemapItem<T>, Double>>, side: Double): Double {
        if (row.isEmpty() || side <= 0.0) return Double.POSITIVE_INFINITY
        val sum = row.sumOf { it.second }
        val minimum = row.minOf { it.second }
        val maximum = row.maxOf { it.second }
        return max(side * side * maximum / (sum * sum), sum * sum / (side * side * minimum))
    }

    private fun <T> placeRow(
        row: List<Pair<TreemapItem<T>, Double>>,
        bounds: TreemapRect,
        result: MutableList<TreemapTile<T>>
    ): TreemapRect {
        val area = row.sumOf { it.second }
        if (bounds.width <= bounds.height) {
            val stripHeight = min(bounds.height, area / bounds.width)
            var left = bounds.left
            for (index in row.indices) {
                val (item, itemArea) = row[index]
                val right = if (index == row.lastIndex) bounds.right
                    else min(bounds.right, left + itemArea / stripHeight)
                result += TreemapTile(item.value, TreemapRect(left, bounds.top, right, bounds.top + stripHeight))
                left = right
            }
            return TreemapRect(bounds.left, bounds.top + stripHeight, bounds.right, bounds.bottom)
        } else {
            val stripWidth = min(bounds.width, area / bounds.height)
            var top = bounds.top
            for (index in row.indices) {
                val (item, itemArea) = row[index]
                val bottom = if (index == row.lastIndex) bounds.bottom
                    else min(bounds.bottom, top + itemArea / stripWidth)
                result += TreemapTile(item.value, TreemapRect(bounds.left, top, bounds.left + stripWidth, bottom))
                top = bottom
            }
            return TreemapRect(bounds.left + stripWidth, bounds.top, bounds.right, bounds.bottom)
        }
    }
}
