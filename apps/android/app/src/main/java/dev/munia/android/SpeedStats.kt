package dev.munia.android

import android.content.Context
import android.content.SharedPreferences

/**
 * The one counting rule for spoken words (plan `android-words-and-speed`): a run of letters
 * or digits is a word, and every Han, kana or Hangul character is a word of its own. The desktop app
 * uses the same rule outside macOS.
 */
internal fun countWords(text: CharSequence): Int {
    var words = 0
    var inWord = false
    var index = 0
    while (index < text.length) {
        val point = Character.codePointAt(text, index)
        index += Character.charCount(point)
        when {
            isCjk(point) -> {
                words++
                inWord = false
            }
            isLetterOrNumber(point) -> {
                if (!inWord) words++
                inWord = true
            }
            !joinsWord(point) -> inWord = false
        }
    }
    return words
}

/** Scripts that count by character. The ranges are the desktop app's. */
private fun isCjk(point: Int) = when (point) {
    in 0x3040..0x30FF, // Hiragana, Katakana
    in 0x3400..0x4DBF, // CJK Extension A
    in 0x4E00..0x9FFF, // CJK Unified Ideographs
    in 0xAC00..0xD7AF, // Hangul syllables
    in 0xF900..0xFAFF, // CJK Compatibility Ideographs
    in 0x20000..0x2FA1F,
    -> true
    else -> false
}

private fun isLetterOrNumber(point: Int) = Character.isAlphabetic(point) || when (Character.getType(point).toByte()) {
    Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER -> true
    else -> false
}

/** An apostrophe, a hyphen, an accent mark or an invisible joiner does not end a word. */
private fun joinsWord(point: Int) = when (point) {
    '\''.code, 0x2019, '-'.code, 0x200C, 0x200D -> true
    else -> when (Character.getType(point).toByte()) {
        Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.COMBINING_SPACING_MARK -> true
        else -> false
    }
}

/** The part of a recording that became text: a part that failed has no words to count. */
internal fun transcribedMs(recordedMs: Long, gaps: List<Pair<ChunkSpan, RelayFailure>>) =
    recordedMs - gaps.sumOf { (span, _) -> span.endMs - span.startMs }

/** Everything behind the speed card: sums only, with no text, no app and no time of day. */
internal data class SpeedTotals(
    val words: Long = 0,
    val speakingMs: Long = 0,
) {
    val isEmpty get() = words == 0L

    /** Null until [MIN_SPEAKING_MS] of dictation was counted. */
    val speakingWpm: Double?
        get() = if (speakingMs < MIN_SPEAKING_MS) null else perMinute(words.toDouble(), speakingMs)

    companion object {
        const val MIN_SPEAKING_MS = 10_000L
    }
}

private fun perMinute(words: Double, milliseconds: Long): Double? =
    if (words > 0 && milliseconds > 0) words * 60_000 / milliseconds else null

/**
 * The totals on this device, for the bubble and Home, which share one process.
 * They are not part of a backup, and [reset] forgets them. Use it on the main thread.
 */
internal class SpeedStats(private val context: Context) {
    private val prefs = context.getSharedPreferences("speed_stats", Context.MODE_PRIVATE)

    val totals: SpeedTotals
        get() = SpeedTotals(
            words = total(WORDS),
            speakingMs = total(SPEAKING_MS),
        )

    /**
     * Adds one Dictate or Translate result that was inserted into [app]. [text] is counted here and
     * not kept, and neither is [app]: it only tells practice in Munia's own fields, which does not
     * count, from the rest. [speakingMs] is the length of the recording.
     */
    fun addDictation(text: CharSequence, speakingMs: Long, app: String?) {
        if (app == context.packageName || speakingMs <= 0) return
        val count = countWords(text)
        if (count == 0) return
        prefs.edit()
            .putLong(WORDS, total(WORDS) + count)
            .putLong(SPEAKING_MS, total(SPEAKING_MS) + speakingMs)
            .apply()
    }

    fun reset() = prefs.edit().clear().apply()

    /** The caller must hold on to [listener]: Android only keeps a weak reference. */
    fun listen(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.registerOnSharedPreferenceChangeListener(listener)

    fun stopListening(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.unregisterOnSharedPreferenceChangeListener(listener)

    private fun total(key: String) = prefs.getLong(key, 0).coerceAtLeast(0)

    private companion object {
        const val WORDS = "words"
        const val SPEAKING_MS = "speaking-ms"
    }
}
