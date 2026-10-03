package me.zhanghai.android.files.storageanalysis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TreemapLayoutTest {
    @Test
    fun placesLargestTileAlongShortSideToAvoidLongThinRectangles() {
        val tiles = TreemapLayout.layout(listOf(
            TreemapItem("large", 50), TreemapItem("small1", 25), TreemapItem("small2", 25)
        ), 100.0, 50.0)
        val large = tiles.first { it.value == "large" }.rect
        assertEquals(50.0, large.width, 0.0001)
        assertEquals(50.0, large.height, 0.0001)
    }

    @Test
    fun rectanglesCoverTheCanvasAndReflectWeights() {
        val tiles = TreemapLayout.layout(
            listOf(TreemapItem("large", 70), TreemapItem("medium", 20), TreemapItem("small", 10)),
            width = 100.0,
            height = 60.0
        )

        assertEquals(3, tiles.size)
        assertEquals(6_000.0, tiles.sumOf { it.rect.area }, 0.001)
        val byValue = tiles.associateBy { it.value }
        assertEquals(4_200.0, byValue.getValue("large").rect.area, 0.001)
        assertEquals(1_200.0, byValue.getValue("medium").rect.area, 0.001)
        assertEquals(600.0, byValue.getValue("small").rect.area, 0.001)
        for (left in tiles.indices) for (right in left + 1 until tiles.size) {
            val a = tiles[left].rect
            val b = tiles[right].rect
            val overlapWidth = minOf(a.right, b.right) - maxOf(a.left, b.left)
            val overlapHeight = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
            assertTrue("treemap rectangles overlap", overlapWidth <= 0.001 || overlapHeight <= 0.001)
        }
    }

    @Test
    fun emptyAndZeroSizedItemsDoNotProduceInvalidRectangles() {
        assertTrue(TreemapLayout.layout(emptyList<TreemapItem<String>>()).isEmpty())
        assertTrue(TreemapLayout.layout(listOf(TreemapItem("zero", 0))).isEmpty())
        assertTrue(TreemapLayout.layout(listOf(TreemapItem("positive", 1)), 0.0, 1.0).isEmpty())
    }
}
