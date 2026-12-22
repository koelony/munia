package dev.munia.android

import java.util.Locale
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TypingTestTest {
    private val meter = TypingMeter()
    private var now = 1_000L
    private var length = 0

    /** One change of the field, [after] ms after the one before. */
    private fun change(grown: Int, after: Long = 200) {
        now += after
        length += grown
        meter.change(now, grown, length)
    }

    private fun type(text: String, keyMs: Long = 200) = repeat(text.length) { change(1, keyMs) }

    private fun assertMeter(characters: Int, milliseconds: Long) {
        assertEquals("characters", characters, meter.characters)
        assertEquals("milliseconds", milliseconds, meter.milliseconds)
    }

    private fun measured(sentence: TypingSentence, typed: String = sentence.text) =
        (checkTyping(sentence, typed, meter) as TypingCheck.Measured).result

    @Test fun theFirstCharacterStartsTheClock() {
        change(1)
        assertMeter(0, 0)
        repeat(100) { change(1) }
        assertMeter(100, 20_000)
    }

    @Test fun aBreakAddsNeitherCharactersNorTime() {
        repeat(11) { change(1) }
        change(1, after = TypingMeter.BREAK_MS + 1)
        assertMeter(10, 2_000)
        change(1)
        assertMeter(11, 2_200)
        change(1, after = TypingMeter.BREAK_MS)
        assertMeter(12, 2_200 + TypingMeter.BREAK_MS)
    }

    @Test fun onlyAChinesePhraseMayTakeLongerThanABreak() {
        repeat(2) { change(1) }
        change(7, after = 20_000) // An English word, swiped after a break.
        assertMeter(1, 200)
        meter.phrases = true
        change(7, after = 20_000)
        assertMeter(8, 20_200)
        change(1, after = 20_000) // One character does not take that long.
        assertMeter(8, 20_200)
    }

    @Test fun aPasteStartsAgainAndDeletingItCostsNothing() {
        repeat(3) { change(1) }
        change(TypingMeter.MAX_CHANGE + 1, after = 3_000)
        assertMeter(0, 0)
        repeat(TypingMeter.MAX_CHANGE + 1) { change(-1) }
        assertMeter(0, 0)
        change(1)
        assertMeter(1, 200)
    }

    @Test fun suggestionsCorrectionsAndSwipedWordsCountWhatTheyLeaveInTheField() {
        change(1)
        change(1)
        change(9) // "re" becomes "restaurant " from the suggestion strip.
        change(8, after = 900) // A swiped word.
        change(-1) // Backspace.
        change(0) // Autocorrect replaces a word by one of the same length.
        assertMeter(17, 200 + 200 + 900 + 200 + 200)
    }

    @Test fun composingLettersCountAsTheChineseCharactersTheyBecome() {
        repeat(10) { change(1) } // "nihaoshijie" in the field while composing
        change(1)
        change(4 - 11) // 你好世界
        assertMeter(4 - 1, 11 * 200)
    }

    @Test fun deletingEverythingStartsAgain() {
        repeat(20) { change(1) }
        change(-20)
        assertMeter(0, 0)
        change(1, after = 5_000)
        assertMeter(0, 0)
        change(1)
        assertMeter(1, 200)
    }

    @Test fun typingOverTheWholeTextStartsAgain() {
        repeat(20) { change(1) }
        change(1 - 20) // Select all, then type a letter.
        assertMeter(0, 0)
        change(1)
        assertMeter(1, 200)
    }

    @Test fun swipingAWordOverTheWholeTextStartsAgain() {
        for (first in listOf(20, 107)) {
            repeat(first) { change(1) }
            change(3 - first)
            assertMeter(0, 0)
            change(4)
            assertMeter(4, 200)
            change(-length)
        }
    }

    @Test fun deletingAPartOrPickingALongChinesePhraseDoesNotStartAgain() {
        repeat(90) { change(1) }
        change(-30) // Sliding over Backspace deletes several words at once.
        assertMeter(89 - 30, 90 * 200)

        meter.reset()
        length = 0
        repeat(42) { change(1) } // "wo'men'jin'wan'..." in the field while composing
        change(11 - 42) // 我們今晚六點在車站等，
        assertMeter(11 - 1, 42 * 200)
    }

    @Test fun leavingTheFieldStopsTheClock() {
        repeat(6) { change(1) }
        meter.interrupt()
        change(1, after = 4_000)
        assertMeter(5, 1_000)
    }

    @Test fun measuresATypedSentence() {
        type(TypingSentence.ENGLISH.text, keyMs = 300) // 200 characters a minute.
        val result = measured(TypingSentence.ENGLISH)
        // The usual rule for typing tests is five characters a word: 40 words a minute.
        assertEquals(40.0, result.wordsPerMinute!!, 1.0)
        assertEquals(false, result.cjk)
    }

    @Test fun measuresChineseInCharacters() {
        for (sentence in listOf(TypingSentence.TRADITIONAL_CHINESE, TypingSentence.SIMPLIFIED_CHINESE)) {
            length = 0
            meter.reset()
            sentence.text.chunked(4).forEach { change(it.length, after = 4_000) }
            val result = measured(sentence)
            // 33 of the 37 characters are words, the rest is punctuation. The first commit of four
            // is not timed, so its share is not counted.
            assertEquals(33.0 * 33 / 37 / 36_000 * 60_000, result.wordsPerMinute!!, 0.01)
            assertTrue(result.cjk)
        }
    }

    @Test fun acceptsMissingCapitalsPunctuationAndAFewMistakes() {
        val typed = TypingSentence.ENGLISH.text.lowercase().replace(",", "").replace("restaurant", "restarant")
        type(typed)
        measured(TypingSentence.ENGLISH, typed)
    }

    @Test fun missedSpacesDoNotJoinTheWordsOfTheSentence() {
        val typed = TypingSentence.ENGLISH.text.replace(" ", "")
        type(typed, keyMs = 300)
        // The same 22 words with 21 characters fewer.
        assertEquals(50.0, measured(TypingSentence.ENGLISH, typed).wordsPerMinute!!, 2.0)
    }

    @Test fun anotherOrUnfinishedTextHasNoSpeed() {
        val sentence = TypingSentence.ENGLISH
        type(sentence.text)
        for (typed in listOf("", " ", "x", sentence.text.take(sentence.text.length / 2), "The quick brown fox jumps over the dog")) {
            assertEquals(typed, TypingCheck.DifferentText, checkTyping(sentence, typed, meter))
        }
    }

    @Test fun pastedOrSpokenTextHasNoSpeed() {
        val sentence = TypingSentence.ENGLISH
        change(sentence.text.length)
        assertEquals(TypingCheck.NotTyped, checkTyping(sentence, sentence.text, meter))

        // Half of it typed is not enough when the rest was pasted.
        meter.reset()
        length = 0
        type(sentence.text.take(40))
        change(sentence.text.length - 40)
        assertEquals(TypingCheck.NotTyped, checkTyping(sentence, sentence.text, meter))
    }

    @Test fun mostOfTheSentenceMustBeTypedByHand() {
        val sentence = TypingSentence.ENGLISH
        fun typedByHand(characters: Int): TypingCheck {
            meter.reset()
            length = 0
            change(sentence.text.length - characters) // The rest was pasted first.
            repeat(characters) { change(1) }
            return checkTyping(sentence, sentence.text, meter)
        }
        assertEquals(TypingCheck.NotTyped, typedByHand(40))
        assertTrue(typedByHand(70) is TypingCheck.Measured)
    }

    @Test fun oneLetterInFiveMayBeWrong() {
        val sentence = TypingSentence.ENGLISH
        type(sentence.text)
        fun check(wrongEvery: Int): TypingCheck {
            var letters = 0
            val typed = sentence.text.map { if (it.isLetter() && ++letters % wrongEvery == 0) '9' else it }
            return checkTyping(sentence, typed.joinToString(""), meter)
        }
        assertTrue(check(wrongEvery = 6) is TypingCheck.Measured)
        assertEquals(TypingCheck.DifferentText, check(wrongEvery = 4))
    }

    @Test fun theSpeedOfSpeechIsNotShown() {
        fun check(sentence: TypingSentence, perMinute: Int): TypingCheck {
            meter.reset()
            length = 0
            val words = countWords(sentence.text).words
            type(sentence.text, keyMs = 60_000L * words / perMinute / sentence.text.length)
            return checkTyping(sentence, sentence.text, meter)
        }
        assertTrue(check(TypingSentence.ENGLISH, 110) is TypingCheck.Measured)
        assertEquals(TypingCheck.TooFast, check(TypingSentence.ENGLISH, 130))
        assertTrue(check(TypingSentence.TRADITIONAL_CHINESE, 190) is TypingCheck.Measured)
        assertEquals(TypingCheck.TooFast, check(TypingSentence.TRADITIONAL_CHINESE, 210))
    }

    @Test fun aWordOfTheEnglishSentenceHasFiveCharacters() {
        val text = TypingSentence.ENGLISH.text
        assertTrue(abs(text.length / 5.0 - countWords(text).words) < 0.5)
    }

    @Test fun startsWithTheSentenceThePersonCanType() {
        fun first(dictatesChinese: Boolean?, vararg tags: String) =
            TypingSentence.first(dictatesChinese, tags.map(Locale::forLanguageTag))
        assertEquals(TypingSentence.ENGLISH, first(false, "zh-Hant-HK"))
        assertEquals(TypingSentence.TRADITIONAL_CHINESE, first(true, "zh-Hant-HK"))
        assertEquals(TypingSentence.TRADITIONAL_CHINESE, first(true, "en-US"))
        assertEquals(TypingSentence.SIMPLIFIED_CHINESE, first(true, "en-US", "zh-Hans-CN"))
        // Some phones leave out the script.
        assertEquals(TypingSentence.SIMPLIFIED_CHINESE, first(true, "zh-CN"))
        assertEquals(TypingSentence.TRADITIONAL_CHINESE, first(true, "zh-TW"))
        // Japanese and Korean have no sentence of their own.
        assertEquals(TypingSentence.ENGLISH, first(true, "ja-JP"))
        assertEquals(TypingSentence.TRADITIONAL_CHINESE, first(true, "ja-JP", "zh-Hant-HK"))
        // Before the first dictation, the first language of the device decides.
        assertEquals(TypingSentence.ENGLISH, first(null, "en-US", "zh-Hans-CN"))
        assertEquals(TypingSentence.SIMPLIFIED_CHINESE, first(null, "zh-Hans-CN", "en-US"))
    }
}
