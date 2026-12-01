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
}
