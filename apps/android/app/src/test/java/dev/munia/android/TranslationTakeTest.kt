package dev.munia.android

import org.junit.Assert.*
import org.junit.Test

class TranslationTakeTest {
    @Test fun waitsForFinalSession() {
        val take = TranslationTake(TranslationLanguage.JAPANESE)
        assertNull(take.accept("One.", null, false))
        assertEquals("One. Two.", take.accept("Two.", null, true))
        assertNull(take.failure)
    }

    @Test fun keepsEarlierFailureThroughFinalSession() {
        val take = TranslationTake(TranslationLanguage.ENGLISH)
        take.accept("", RelayFailure.TIMEOUT, false)
        take.accept("Hello", null, true)
        assertEquals(RelayFailure.TIMEOUT, take.failure)
    }
}
