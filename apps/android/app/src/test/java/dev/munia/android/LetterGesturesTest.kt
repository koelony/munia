package dev.munia.android

import org.junit.Assert.*
import org.junit.Test

class LetterGesturesTest {
    @Test fun tapAndHoldAcceptTinyJitter() {
        val path = LetterGesturePath(32f)
        assertEquals(LetterGesture.TAP, path.sample(2f, -2f, 299))
        assertEquals(LetterGesture.HOLD, path.sample(3f, 2f, 300))
    }

    @Test fun flickChecksDistanceAngleAndHalfWidth() {
        fun sample(dx: Float, dy: Float) = LetterGesturePath(32f).sample(dx, dy, 100)
        assertEquals(LetterGesture.CANCEL, sample(0f, 17.9f))
        assertEquals(LetterGesture.FLICK_DOWN, sample(0f, 18f))
        assertEquals(LetterGesture.FLICK_DOWN, sample(10.7f, 18f))
        assertEquals(LetterGesture.CANCEL, sample(10.9f, 18f))
        assertEquals(LetterGesture.CANCEL, sample(16f, 32f))
        assertEquals(LetterGesture.CANCEL, sample(0f, -24f))
    }

    @Test fun aVerticalFlickMayContinueAcrossARow() {
        assertEquals(LetterGesture.FLICK_DOWN, LetterGesturePath(31f).sample(0f, 25f, 120, enteredOtherKey = true))
    }

    @Test fun leavingTheCellSidewaysReservesGlideEvenIfTheFingerReturns() {
        val path = LetterGesturePath(32f)
        assertEquals(LetterGesture.GLIDE_RESERVED, path.sample(8f, 18f, 70, outsideColumn = true))
        assertEquals(LetterGesture.GLIDE_RESERVED, path.sample(0f, 20f, 120))
        assertEquals(LetterGesture.GLIDE_RESERVED, LetterGesturePath(32f).sample(20f, 27f, 100))
        assertEquals(LetterGesture.GLIDE_RESERVED, LetterGesturePath(32f).sample(8f, -14f, 100, enteredOtherKey = true))
    }

    @Test fun enteringTheRowAboveReservesThePathEvenAfterAValidDownstroke() {
        val path = LetterGesturePath(32f)
        assertEquals(LetterGesture.GLIDE_RESERVED, path.sample(0f, -4f, 60, enteredOtherKey = true))
        assertEquals(LetterGesture.GLIDE_RESERVED, path.sample(0f, 20f, 120))
    }

    @Test fun returningAfterSignificantMotionCannotBecomeATapOrAHold() {
        val path = LetterGesturePath(32f)
        assertEquals(LetterGesture.CANCEL, path.sample(4f, -8f, 60))
        assertEquals(LetterGesture.CANCEL, path.sample(0f, 0f, 310))
    }

    @Test fun mapsHaveDigitsAndTheExpectedPunctuationForEachMode() {
        val top = "qwertyuiop"
        for (mode in listOf(KeyboardMode.ENGLISH, KeyboardMode.CHINESE)) {
            assertEquals("1234567890", top.map { SecondaryKeys.forLetter(it, mode, EditorKind.TEXT) }.joinToString(""))
        }
        assertEquals("@", SecondaryKeys.forLetter('a', KeyboardMode.ENGLISH, EditorKind.TEXT))
        assertEquals("?", SecondaryKeys.forLetter('m', KeyboardMode.ENGLISH, EditorKind.TEXT))
        assertEquals("。", SecondaryKeys.forLetter('l', KeyboardMode.CHINESE, EditorKind.TEXT))
        assertEquals("～", SecondaryKeys.forLetter('m', KeyboardMode.CHINESE, EditorKind.TEXT))
        assertEquals('2', SecondaryKeys.toneDigit("2", ChineseLayout.JYUTPING, topRow = true))
        assertNull(SecondaryKeys.toneDigit("2", ChineseLayout.CANGJIE, topRow = true))
        assertNull(SecondaryKeys.toneDigit("2", ChineseLayout.QUICK, topRow = true))
    }

    @Test fun restrictedFieldsHaveAnAppropriateSecondaryMap() {
        val ascii = "qwertyuiopasdfghjklzxcvbnm".mapNotNull {
            SecondaryKeys.forLetter(it, KeyboardMode.CHINESE, EditorKind.PASSWORD)
        }
        assertEquals(26, ascii.size)
        assertTrue(ascii.all { it.single().code < 128 })
        assertEquals("/.-_:", "asdfg".map {
            SecondaryKeys.forLetter(it, KeyboardMode.ENGLISH, EditorKind.URL)
        }.joinToString(""))
        assertEquals("@", SecondaryKeys.forLetter('a', KeyboardMode.ENGLISH, EditorKind.EMAIL))
        for (kind in listOf(EditorKind.NUMBER, EditorKind.PHONE, EditorKind.DATETIME, EditorKind.UNAVAILABLE)) {
            assertNull(SecondaryKeys.forLetter('q', KeyboardMode.ENGLISH, kind))
        }
    }
}
