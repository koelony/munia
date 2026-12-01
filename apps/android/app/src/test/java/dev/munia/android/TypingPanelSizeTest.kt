package dev.munia.android

import org.junit.Assert.*
import org.junit.Test

class TypingPanelSizeTest {
    @Test fun portraitKeepsTheExistingTouchTargets() {
        val size = TypingPanelSize.forScreen(false, 711, 24, KeyboardPage.LETTERS)
        assertFalse(size.compact)
        assertEquals(MIN_TOUCH_DP, size.row)
        assertEquals(MIN_TOUCH_DP, size.bar)
    }

    @Test fun landscapeFitsItsControlsRowsAndExpandedCandidateGridInTheSameBudget() {
        for (height in listOf(270, 320, 412, 580)) {
            for (page in listOf(KeyboardPage.LETTERS, KeyboardPage.NUMBER_PAD)) {
                val padding = 24
                val size = TypingPanelSize.forScreen(true, height, padding, page)
                val rows = if (page == KeyboardPage.NUMBER_PAD) 5 else 4
                val body = size.row * rows + size.gap * (rows - 1)
                assertEquals(body, size.grid)
                assertTrue(size.bar + size.gap + body + padding <= height * 45 / 100)
                assertTrue(size.bar >= size.row || height > 412)
            }
        }
    }
}
