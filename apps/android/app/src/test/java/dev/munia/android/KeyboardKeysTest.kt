package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardKeysTest {
    @Test fun wordDeletionTakesTrailingSpacesAndTheWord() {
        assertEquals(5, BackspaceRepeat.wordLength("hello"))
        assertEquals(6, BackspaceRepeat.wordLength("say hello "))
        assertEquals(1, BackspaceRepeat.wordLength("done."))
        assertEquals(2, BackspaceRepeat.wordLength("好嘢"))
        assertEquals(0, BackspaceRepeat.wordLength(""))
    }

    @Test fun repeatAccelerates() {
        assertEquals(100L, BackspaceRepeat.interval(0))
        assertTrue(BackspaceRepeat.interval(5) < BackspaceRepeat.interval(1))
        assertEquals(35L, BackspaceRepeat.interval(50))
    }

    @Test fun cursorDragStepsCarryTheRemainder() {
        val drag = CursorDrag(10f)
        assertEquals(0, drag.feed(6f))
        assertEquals(1, drag.feed(6f))   // 12 -> one step, 2 carried
        assertEquals(2, drag.feed(19f))  // 21 -> two steps, 1 carried
        assertEquals(-1, drag.feed(-12f)) // -11 -> one step left
        drag.reset()
        assertEquals(0, drag.feed(-9f))
    }
}
