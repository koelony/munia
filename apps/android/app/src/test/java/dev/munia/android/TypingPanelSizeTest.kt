package dev.munia.android

import org.junit.Assert.*
import org.junit.Test

class TypingPanelSizeTest {
    @Test fun portraitHeightSettingsPreserveTheMinimumTouchPitch() {
        val pitches = KeyboardHeight.entries.map {
            TypingPanelSize.forScreen(false, 711, 24, KeyboardPage.LETTERS, it).row
        }
        assertEquals(listOf(48, 52, 58), pitches)
        assertEquals(KeyboardHeight.NORMAL, KeyboardHeight.restore("invalid"))
        assertEquals(KeyboardHeight.TALL, KeyboardHeight.restore("TALL"))
    }

    @Test fun landscapePrioritizesRowsOnTheReferenceEmulator() {
        val size = TypingPanelSize.forScreen(true, 320, 50, KeyboardPage.LETTERS)
        assertTrue(size.compact)
        assertTrue(size.row >= 38)
        assertTrue(size.row > size.bar)
        assertEquals(size.row * 4, size.grid)
        assertTrue(size.bar + size.grid + 50 <= 240)
    }

    @Test fun landscapeNumberPadAccountsForItsExtraRow() {
        val size = TypingPanelSize.forScreen(true, 320, 50, KeyboardPage.NUMBER_PAD)
        assertEquals(size.row * 5, size.grid)
        assertTrue(size.bar + size.grid + 50 <= 240)
    }
    @Test fun anOptionalNumberRowAddsAShortPitchToTheLetterGrid() {
        for (landscape in listOf(false, true)) {
            val size = TypingPanelSize.forScreen(landscape, 320, 50, KeyboardPage.LETTERS, showNumberRow = true)
            assertTrue(size.number in 1 until size.row)
            assertEquals(size.row * 4 + size.number, size.grid)
        }
    }

    @Test fun landscapeBudgetIncludesTheTipAndNumberRowTogether() {
        val size = TypingPanelSize.forScreen(true, 320, 50, KeyboardPage.LETTERS,
            showNumberRow = true, showGestureTip = true)
        assertTrue(size.tip > 0)
        assertTrue(size.bar + size.grid + size.tip + 50 <= 272)
        assertEquals(size.row * 4 + size.number, size.grid)
    }
}
