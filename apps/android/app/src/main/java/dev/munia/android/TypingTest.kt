package dev.munia.android

import java.util.Locale

/** The sentence to type. It has to be in the language of the keyboard, not of the app. */
internal enum class TypingSentence(val title: Int, val text: String, val cjk: Boolean) {
    ENGLISH(
        R.string.language_english,
        "We can meet at the station around six, then walk to the new restaurant by the river and share some hot soup.",
        cjk = false,
    ),
    TRADITIONAL_CHINESE(
        R.string.language_traditional,
        "我們今晚六點在車站等，然後一起去河邊吃飯，記得帶雨傘，因為天氣可能會變冷。",
        cjk = true,
    ),
    SIMPLIFIED_CHINESE(
        R.string.language_simplified,
        "我们今晚六点在车站等，然后一起去河边吃饭，记得带雨伞，因为天气可能会变冷。",
        cjk = true,
    ),
    ;

    companion object {
        /**
         * The likely one to start with. [dictatesChinese] is null before the first dictation, and
         * [languages] are those of the device, in the order the person gave them.
         */
        fun first(dictatesChinese: Boolean?, languages: List<Locale>): TypingSentence {
            val chinese = languages.firstOrNull { it.language == "zh" }
            return when {
                !(dictatesChinese ?: (chinese == languages.first())) -> ENGLISH
                chinese != null -> if (chinese.isTraditional) TRADITIONAL_CHINESE else SIMPLIFIED_CHINESE
                // Dictation counts these as Chinese, but the test has no sentence in them.
                languages.any { it.language == "ja" || it.language == "ko" } -> ENGLISH
                else -> TRADITIONAL_CHINESE
            }
        }

        /** Some phones leave out the script. Then the region tells. */
        private val Locale.isTraditional
            get() = script == "Hant" || script.isEmpty() && country in listOf("HK", "MO", "TW")
    }
}

/**
 * Times the typing in the test's own field (plan `android-words-and-speed`). It gets the size and the
 * moment of each change, never the characters.
 *
 * A change belongs to the time since the change before it. Two kinds of change add neither characters
 * nor time: the first one, because nothing says when it began, and one after a break. A new attempt
 * starts when (nearly) everything was deleted or typed over, and after a change that adds too much for
 * typing, such as a paste or a spoken sentence.
 */
internal class TypingMeter {
    private var last: Long? = null

    /** For Chinese: a keyboard can keep a whole phrase to itself and hand it over in one change. */
    var phrases = false
    var characters = 0
        private set
    var milliseconds = 0L
        private set

    /** [grown] is what the change added to the text, below zero when it removed some. */
    fun change(at: Long, grown: Int, length: Int) {
        if (grown > MAX_CHANGE || length * STARTED_OVER < length - grown) reset()
        val previous = last
        last = at.takeIf { length > 0 }
        val longest = if (phrases) maxOf(BREAK_MS, grown * PHRASE_MS_PER_CHARACTER) else BREAK_MS
        if (previous == null || at - previous > longest) return
        characters += grown
        milliseconds += at - previous
        if (characters <= 0) {
            // Nothing that was typed is left, for example while a paste is deleted: no time either.
            characters = 0
            milliseconds = 0
        }
    }

    /** The person left the field, for example to change the keyboard. */
    fun interrupt() {
        last = null
    }

    fun reset() {
        last = null
        characters = 0
        milliseconds = 0
    }

    companion object {
        /**
         * Longer than the 2 seconds on desktop, which sees every key. Here a whole word (swipe typing)
         * or phrase (a Chinese keyboard) can arrive as one change, several seconds after the last one.
         */
        const val BREAK_MS = 10_000L

        /** A slow person needs longer than a break for a long Chinese phrase. */
        const val PHRASE_MS_PER_CHARACTER = 3_000L

        /** Well above one word or one Chinese phrase, which are the most that a keyboard adds at once. */
        const val MAX_CHANGE = 24

        /**
         * Less than one part in six is left: the person selected the text and typed over it. The letters
         * of a Chinese phrase also shrink when it is picked, but to no less than that.
         */
        const val STARTED_OVER = 6
    }
}

internal sealed interface TypingCheck {
    data class Measured(val result: TypingResult) : TypingCheck

    /** The field does not hold the sentence. */
    data object DifferentText : TypingCheck

    /** Too little was typed by hand to say how fast. */
    data object NotTyped : TypingCheck

    /** Faster than people type on a phone, so it was spoken or pasted in small pieces. */
    data object TooFast : TypingCheck
}

/** Judges a finished test. It gives a speed only when most of the sentence was really typed. */
internal fun checkTyping(sentence: TypingSentence, typed: CharSequence, meter: TypingMeter): TypingCheck {
    val wanted = wordCharacters(sentence.text)
    val got = wordCharacters(typed)
    if (editDistance(wanted, got) > wanted.length * MAX_ERRORS) return TypingCheck.DifferentText
    val share = meter.characters.toFloat() / typed.length
    if (share < MIN_TYPED_SHARE) return TypingCheck.NotTyped
    // The words of the sentence: a missed space would join two words of the typed text.
    val words = countWords(sentence.text).words * share.coerceAtMost(1f) * got.length / wanted.length
    val result = TypingResult(words, meter.milliseconds, sentence.cjk)
    val speed = result.wordsPerMinute ?: return TypingCheck.NotTyped
    val fastest = if (sentence.cjk) MAX_CHINESE_CHARACTERS_A_MINUTE else MAX_ENGLISH_WORDS_A_MINUTE
    return if (speed > fastest) TypingCheck.TooFast else TypingCheck.Measured(result)
}

private fun wordCharacters(text: CharSequence) = text.filter(Char::isLetterOrDigit).toString().lowercase()

/** Levenshtein distance: the fewest characters to add, remove or replace. */
private fun editDistance(from: String, to: String): Int {
    var above = IntArray(to.length + 1) { it }
    for (row in 1..from.length) {
        val current = IntArray(to.length + 1)
        current[0] = row
        for (column in 1..to.length) {
            val replace = above[column - 1] + if (from[row - 1] == to[column - 1]) 0 else 1
            current[column] = minOf(replace, above[column] + 1, current[column - 1] + 1)
        }
        above = current
    }
    return above[to.length]
}

/** Room for typing mistakes, but not for another text. */
private const val MAX_ERRORS = 0.2f
private const val MIN_TYPED_SHARE = 0.5f

/** The fastest of 37,000 people in a study of phone typing reached 85 (plan `android-words-and-speed`). */
private const val MAX_ENGLISH_WORDS_A_MINUTE = 120.0

/** About as much text as 120 English words. */
private const val MAX_CHINESE_CHARACTERS_A_MINUTE = 200.0
