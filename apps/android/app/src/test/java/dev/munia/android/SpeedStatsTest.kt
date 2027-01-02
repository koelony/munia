package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpeedStatsTest {
    @Test fun countsEnglishWordsWithoutPunctuation() {
        assertEquals(4, countWords("Hello, world! How's it..."))
        assertEquals(4, countWords("A well-known fact: don\u2019t"))
        assertEquals(3, countWords("  line one\n\ttwo  "))
        assertEquals(3, countWords("cafe\u0301 au lait"))
        assertEquals(2, countWords("Room 42"))
    }

    @Test fun countsEachChineseCharacterAndNoPunctuation() {
        assertEquals(4, countWords("你好，世界！"))
        assertEquals(10, countWords("我哋今晚六點喺車站等。"))
        // Cantonese characters outside the first Unicode plane take two UTF-16 units each.
        assertEquals(4, countWords("\uD842\uDFB7\uD843\uDD71\uD860\uDEE2來"))
        assertEquals(5, countWords("カタカナ語"))
    }

    @Test fun countsMixedTextWithOrWithoutSpaces() {
        assertEquals(7, countWords("我哋 meeting 改咗去 3pm。"))
        assertEquals(5, countWords("用Munia打字啦"))
        assertEquals(5, countWords("Send the 報告 today"))
    }

    @Test fun countsNothingInEmptyTextSymbolsAndEmoji() {
        for (text in listOf("", "  \n ", "...!?", "，。「」", "- -", "\uD83D\uDC4D\uD83C\uDFFD \u2764\uFE0F")) {
            assertEquals(text, 0, countWords(text))
        }
    }

    @Test fun aFailedPartOfTheRecordingIsNotSpeakingTime() {
        val failure = RelayFailure.entries.first()
        assertEquals(60_000L, transcribedMs(60_000, emptyList()))
        assertEquals(35_000L, transcribedMs(60_000, listOf(ChunkSpan(1, 20_000, 45_000) to failure)))
    }

    @Test fun speakingSpeedAppearsAtTenSecondsOfSpeech() {
        assertNull(SpeedTotals().speakingWpm)
        assertNull(SpeedTotals(words = 25, speakingMs = 9_999).speakingWpm)
        assertEquals(150.0, SpeedTotals(words = 25, speakingMs = 10_000).speakingWpm!!, 0.0)
        assertEquals(120.0, SpeedTotals(words = 240, speakingMs = 120_000).speakingWpm!!, 0.0)
    }
}
