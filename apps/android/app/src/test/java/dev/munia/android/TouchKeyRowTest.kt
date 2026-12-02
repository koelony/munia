package dev.munia.android

import org.junit.Assert.*
import org.junit.Test

class TouchKeyRowTest {
    @Test fun visibleGapTouchesGoToTheNearestCell() {
        val cells = keyCells(300, List(10) { 2 })
        fun hit(x: Int) = cells.indexOfFirst { x in it.left until it.right }
        assertEquals(0, hit(0))
        assertEquals(0, hit(29))
        assertEquals(1, hit(30))
        assertEquals(9, hit(299))
    }

    @Test fun staggerInsetsBelongToTheEdgeKeys() {
        val cells = keyCells(300, List(9) { 2 }, stagger = true)
        assertEquals(KeyCell(0, 45, 15, 0), cells.first())
        assertEquals(KeyCell(255, 300, 0, 15), cells.last())
        assertEquals(0, cells.indexOfFirst { 5 in it.left until it.right })
        assertEquals(8, cells.indexOfFirst { 294 in it.left until it.right })
    }

    @Test fun staggerAndWeightedModifiersTileEveryPixelAtAnOddWidth() {
        for (cells in listOf(
            keyCells(319, List(9) { 2 }, stagger = true),
            keyCells(319, listOf(3) + List(7) { 2 } + 3),
        )) {
            assertEquals((0 until 319).toList(), cells.flatMap { (it.left until it.right).toList() })
        }
        assertEquals(45, keyCells(300, listOf(3) + List(7) { 2 } + 3).first().right)
    }
}
