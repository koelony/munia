package dev.munia.android

import org.junit.Assert.*
import org.junit.Test

class KeyboardAccessibilityTest {
    @Test fun radicalNamesIncludeTheirLatinKeys() {
        assertEquals("日, A", KeyboardDescriptions.radical('日', "a"))
        assertEquals("難, X", KeyboardDescriptions.radical('難', "X"))
        assertEquals(26, CangjieKeys.RADICALS.toSet().size)
    }

    @Test fun secondariesAndShiftStatesAreDescribed() {
        assertEquals("q, secondary 1", KeyboardDescriptions.letter("q", "1"))
        assertEquals("a, secondary At sign", KeyboardDescriptions.letter("a", "@"))
        assertEquals("Q", KeyboardDescriptions.letter("Q", null))
        assertEquals("Caps Lock on", KeyboardDescriptions.shift(Shift.LOCKED))
        assertEquals(4, Shift.entries.map(KeyboardDescriptions::shift).toSet().size)
    }

    @Test fun candidatesKeepTheSameOrdinalAcrossStripAndGrid() {
        assertEquals("我哋, candidate 1 of 8", KeyboardDescriptions.candidate("我哋", 0, 8))
        assertEquals("我, candidate 8 of 8", KeyboardDescriptions.candidate("我", 7, 8))
        assertEquals("Composing 日月", KeyboardDescriptions.composition("日月"))
    }

    @Test fun symbolDescriptionsDistinguishAsciiAndChinesePunctuation() {
        assertEquals("Comma", KeyboardDescriptions.symbol(","))
        assertEquals("Full-width comma", KeyboardDescriptions.symbol("，"))
        assertEquals("Chinese ellipsis", KeyboardDescriptions.symbol("……"))
        assertEquals("Hong Kong dollars", KeyboardDescriptions.symbol("HK$"))
    }

    @Test fun footersKeepFortyEightDpWhereTheirKeysFit() {
        assertEquals(48, footerKeyWidth(320, 5))
        assertEquals(46, footerKeyWidth(320, 6))
        assertEquals(48, footerKeyWidth(360, 6))
    }
}
