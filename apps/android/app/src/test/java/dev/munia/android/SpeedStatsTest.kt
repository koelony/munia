package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedStatsTest {
    private fun words(text: String) = countWords(text).words

    @Test fun countsEnglishWordsWithoutPunctuation() {
        assertEquals(4, words("Hello, world! How's it..."))
        assertEquals(4, words("A well-known fact: don\u2019t"))
        assertEquals(3, words("  line one\n\ttwo  "))
        assertEquals(3, words("cafe\u0301 au lait"))
        assertEquals(2, words("Room 42"))
        assertEquals(0, countWords("Hello").cjk)
    }

    @Test fun countsEachChineseCharacterAndNoPunctuation() {
        assertEquals(WordCount(4, 4), countWords("你好，世界！"))
        assertEquals(WordCount(10, 10), countWords("我哋今晚六點喺車站等。"))
        // Cantonese characters outside the first Unicode plane take two UTF-16 units each.
        assertEquals(WordCount(4, 4), countWords("\uD842\uDFB7\uD843\uDD71\uD860\uDEE2來"))
        assertEquals(WordCount(5, 5), countWords("カタカナ語"))
    }

    @Test fun countsMixedTextWithOrWithoutSpaces() {
        assertEquals(WordCount(7, 5), countWords("我哋 meeting 改咗去 3pm。"))
        assertEquals(WordCount(5, 4), countWords("用Munia打字啦"))
        assertEquals(WordCount(5, 2), countWords("Send the 報告 today"))
    }

    @Test fun countsNothingInEmptyTextSymbolsAndEmoji() {
        for (text in listOf("", "  \n ", "...!?", "，。「」", "- -", "\uD83D\uDC4D\uD83C\uDFFD \u2764\uFE0F")) {
            assertEquals(text, WordCount(0, 0), countWords(text))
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

    @Test fun typingSpeedNeedsAFinishedTest() {
        val spoken = SpeedTotals(words = 150, speakingMs = 60_000)
        assertNull(spoken.typingWpm)
        assertNull(spoken.timesFaster)
        assertEquals(40.0, spoken.copy(typing = TypingResult(20f, 30_000, false)).typingWpm!!, 0.0)
        assertNull(TypingResult(0f, 30_000, false).wordsPerMinute)
        assertNull(TypingResult(20f, 0, false).wordsPerMinute)
    }

    @Test fun timesFasterNeedsBothSpeeds() {
        val typing = TypingResult(25f, 30_000, false)
        assertEquals(3.0, SpeedTotals(words = 150, speakingMs = 60_000, typing = typing).timesFaster!!, 0.0)
        assertNull(SpeedTotals(words = 20, speakingMs = 8_000, typing = typing).timesFaster)
        // Level or slower is not "faster".
        assertNull(SpeedTotals(words = 52, speakingMs = 60_000, typing = typing).timesFaster)
        assertNull(SpeedTotals(words = 30, speakingMs = 60_000, typing = typing).timesFaster)
    }

    @Test fun chineseCharactersAreNotComparedWithEnglishWords() {
        val chinese = TypingResult(40f, 60_000, cjk = true)
        val english = TypingResult(40f, 60_000, cjk = false)
        val spoken = SpeedTotals(words = 200, cjkWords = 180, speakingMs = 60_000)
        assertTrue(spoken.dictatesCjk)
        assertEquals(5.0, spoken.copy(typing = chinese).timesFaster!!, 0.0)
        assertNull(spoken.copy(typing = english).timesFaster)
        assertFalse(spoken.copy(typing = english).sameLanguage)
        assertNull(spoken.copy(cjkWords = 20, typing = chinese).timesFaster)
        assertFalse(SpeedTotals().dictatesCjk)
    }
}
