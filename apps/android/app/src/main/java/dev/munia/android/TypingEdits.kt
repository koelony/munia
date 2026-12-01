package dev.munia.android

import android.text.InputType
import android.view.inputmethod.EditorInfo
import java.util.Locale

internal enum class Shift {
    LOWER, AUTO, ONE_SHOT, LOCKED;

    fun letter(text: String) = if (this == LOWER) text else text.uppercase(Locale.ROOT)
}

internal data class ShiftState(val shift: Shift = Shift.LOWER, private val lastTap: Long? = null) {
    fun tap(now: Long): ShiftState = when {
        shift == Shift.LOCKED -> ShiftState(Shift.LOWER, now)
        lastTap != null && now - lastTap in 0..DOUBLE_TAP_MS -> ShiftState(Shift.LOCKED)
        shift == Shift.LOWER -> ShiftState(Shift.ONE_SHOT, now)
        else -> ShiftState(Shift.LOWER, now)
    }

    fun lock() = ShiftState(Shift.LOCKED)

    fun editorCaps(capitalize: Boolean): ShiftState =
        if (lastTap != null || shift == Shift.ONE_SHOT || shift == Shift.LOCKED) this
        else ShiftState(if (capitalize) Shift.AUTO else Shift.LOWER)

    fun afterEdit(letter: Boolean, capitalize: Boolean): ShiftState =
        if (shift == Shift.LOCKED || shift == Shift.ONE_SHOT && !letter) ShiftState(shift)
        else ShiftState().editorCaps(capitalize)

    private companion object {
        const val DOUBLE_TAP_MS = 300L
    }
}

internal sealed interface EnterCommand {
    data object Newline : EnterCommand
    data object EnterKey : EnterCommand
    data class Action(val id: Int, val label: String) : EnterCommand

    companion object {
        fun from(inputType: Int, imeOptions: Int, customLabel: String? = null, customId: Int = 0): EnterCommand {
            val multiline = inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT &&
                inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0
            if (multiline || imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0) return Newline
            if (!customLabel.isNullOrBlank()) return Action(customId, customLabel)
            val action = imeOptions and EditorInfo.IME_MASK_ACTION
            val label = when (action) {
                EditorInfo.IME_ACTION_GO -> "Go"
                EditorInfo.IME_ACTION_SEARCH -> "Search"
                EditorInfo.IME_ACTION_SEND -> "Send"
                EditorInfo.IME_ACTION_NEXT -> "Next"
                EditorInfo.IME_ACTION_PREVIOUS -> "Previous"
                EditorInfo.IME_ACTION_DONE -> "Done"
                else -> return EnterKey
            }
            return Action(action, label)
        }
    }
}

internal data class FirstSpace(val cursorAfterSpace: Int, val pressedAt: Long) {
    fun canReplace(cursor: Int, preceding: CharSequence, now: Long): Boolean =
        cursor == cursorAfterSpace && now - pressedAt in 0..MAX_INTERVAL_MS &&
            preceding.endsWith(' ') && endsInWord(preceding.dropLast(1))

    companion object {
        private const val MAX_INTERVAL_MS = 400L

        fun endsInWord(text: CharSequence): Boolean {
            var end = text.length
            while (end > 0) {
                val point = Character.codePointBefore(text, end)
                when (Character.getType(point)) {
                    Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(),
                    Character.ENCLOSING_MARK.toInt() -> end -= Character.charCount(point)
                    else -> return Character.isLetterOrDigit(point)
                }
            }
            return false
        }
    }
}

/** Extended grapheme length in UTF-16 units, as expected by InputConnection. */
internal fun lastGraphemeLength(text: CharSequence): Int {
    val matches = graphemes.matcher(text)
    var length = 0
    while (matches.find()) length = matches.end() - matches.start()
    return length
}

/** Largest suffix within the UTF-16 budget that starts on a grapheme boundary. */
internal fun graphemeTailWithin(text: CharSequence, units: Int): Int {
    val matches = graphemes.matcher(text)
    while (matches.find()) {
        if (matches.start() >= text.length - units) return text.length - matches.start()
    }
    return 0
}

private val graphemes = java.util.regex.Pattern.compile("\\X")

/** UTF-16 units before the cursor. Han, Kana and Hangul form a separate run in mixed text. */
internal fun previousWordLength(before: CharSequence): Int {
    val matches = graphemes.matcher(before)
    val starts = buildList { while (matches.find()) add(matches.start()) }
    fun kind(index: Int): WordClass {
        val start = starts[index]
        val end = starts.getOrElse(index + 1) { before.length }
        if (before[end - 1] == '\u20e3') return WordClass.OTHER // Emoji keycap.
        return wordClass(Character.codePointAt(before, start))
    }
    var last = starts.lastIndex
    while (last >= 0 && kind(last) == WordClass.SPACE) last--
    if (last < 0) return before.length

    var first = last
    val runKind = kind(last)
    if (runKind == WordClass.WORD || runKind == WordClass.CJK) {
        while (first > 0) {
            val point = Character.codePointAt(before, starts[first - 1])
            if (kind(first - 1) == runKind) first--
            else if (runKind == WordClass.WORD && first > 1 && (point == '\''.code || point == '’'.code) &&
                kind(first - 2) == runKind
            ) first -= 2
            else break
        }
    }
    return before.length - starts[first]
}

private enum class WordClass { SPACE, WORD, CJK, OTHER }

private fun wordClass(point: Int): WordClass = when {
    Character.isWhitespace(point) || Character.isSpaceChar(point) -> WordClass.SPACE
    !Character.isLetterOrDigit(point) -> WordClass.OTHER
    Character.UnicodeScript.of(point) in cjkScripts -> WordClass.CJK
    else -> WordClass.WORD
}

private val cjkScripts = setOf(
    Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA,
    Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL,
)
