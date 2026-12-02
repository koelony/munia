package dev.munia.android

import kotlin.math.abs

internal enum class LetterGesture { TAP, HOLD, FLICK_DOWN, GLIDE_RESERVED, CANCEL }

/** One pointer's path from its starting key. Distances are in dp. */
internal class LetterGesturePath(private val keyWidth: Float) {
    private var moved = false
    private var reserved = false

    fun sample(dx: Float, dy: Float, elapsed: Long, outsideRow: Boolean = false,
               outsideColumn: Boolean = false): LetterGesture {
        val sideways = abs(dx)
        moved = moved || dx * dx + dy * dy > JITTER_DP * JITTER_DP
        val downward = dy > 0 && sideways < .6f * dy && sideways < keyWidth / 2
        reserved = reserved || sideways > .6f * keyWidth ||
            moved && (outsideColumn || outsideRow && !downward && sideways > JITTER_DP)
        return when {
            reserved -> LetterGesture.GLIDE_RESERVED
            downward && dy >= FLICK_DP -> LetterGesture.FLICK_DOWN
            moved -> LetterGesture.CANCEL
            elapsed >= HOLD_MS -> LetterGesture.HOLD
            else -> LetterGesture.TAP
        }
    }

    companion object {
        const val HOLD_MS = 300L
        const val JITTER_DP = 6f
        const val FLICK_DP = 18f
    }
}

internal object SecondaryKeys {
    private val top = "qwertyuiop".zip("1234567890").toMap()
    private const val LOWER_KEYS = "asdfghjklzxcvbnm"
    private val latin = LOWER_KEYS.zip("@#\$_&-+()*\"':;!?").toMap()
    private val chinese = LOWER_KEYS.zip("，？！：；、「」。『』（）…—～").toMap()
    private val url = "asdfg".zip("/.-_:").toMap()

    fun forLetter(letter: Char, mode: KeyboardMode, kind: EditorKind): String? {
        val symbols = when (kind) {
            EditorKind.NUMBER, EditorKind.PHONE, EditorKind.DATETIME, EditorKind.UNAVAILABLE -> return null
            EditorKind.URL -> url
            EditorKind.TEXT -> if (mode == KeyboardMode.CHINESE) chinese else latin
            EditorKind.EMAIL, EditorKind.PASSWORD -> latin
        }
        return (top[letter] ?: symbols[letter])?.toString()
    }

    fun toneDigit(secondary: String?, layout: ChineseLayout?, topRow: Boolean): Char? =
        secondary?.singleOrNull()?.takeIf { topRow && layout == ChineseLayout.JYUTPING && it in '1'..'6' }
}
