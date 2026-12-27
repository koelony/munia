package dev.munia.android

/** Dictated text that is in no field, kept in memory until the user copies or dismisses it. */
internal class BubbleResult {
    private val earlier = mutableListOf<String>()
    private val parts = mutableListOf<String>()
    /** The text of this take is in the field too. Its popup only offers another copy. */
    private var inserted = false
    /** The current take has undelivered chunks. */
    val pending get() = parts.isNotEmpty()
    /** There is text to copy, from the current take or from earlier ones. */
    val waiting get() = pending || earlier.isNotEmpty()
    /** One text per take, oldest first. */
    val texts get() = if (pending) earlier + stitch(parts) else earlier.toList()
    val text get() = texts.joinToString("\n")

    /** A new take begins. Text the last one left behind waits next to it. */
    fun startTake() {
        if (pending && !inserted) earlier += stitch(parts)
        dropTake()
    }

    /** Forgets the current take only. */
    fun dropTake() {
        parts.clear()
        inserted = false
    }

    /** Offers a copy of text that did go in. It gives way to text that did not, and goes with the next take. */
    fun offerCopy(text: String) {
        if (waiting || text.isBlank()) return
        parts.add(text)
        inserted = true
    }

    fun deliver(chunk: String, insert: (String) -> Boolean): Boolean {
        if (chunk.isBlank()) return false
        if (!pending && insert(chunk)) return true
        parts.add(chunk)
        return false
    }

    fun clear() {
        earlier.clear()
        dropTake()
    }
}

/** Android node equality compares the source node ID and window ID. */
internal data class BubbleField<T>(val window: Int, val owner: String, val node: T)

/** Once the original field loses focus, later chunks from this take stay in the bubble. */
internal class BubbleDestination<T>(field: BubbleField<T>) {
    private var original: BubbleField<T>? = field

    fun accepts(current: BubbleField<T>?): Boolean {
        if (current == null) return false
        if (original != current) original = null
        return original != null
    }

    val isValid: Boolean get() = original != null

    fun invalidate() { original = null }
}

internal data class BubbleEditorSnapshot(val text: String, val start: Int, val end: Int) {
    fun insertion(current: BubbleEditorSnapshot?, transcript: String): SpliceResult? =
        if (this == current && start in 0..text.length && end in 0..text.length)
            FloatingTextInsertion.splice(text, start, end, transcript)
        else null
}

/**
 * Result of splicing a transcript into existing field text at the active cursor/selection range.
 */
internal data class SpliceResult(
    /** Complete field contents after splicing. */
    val fullText: String,
    /** The context-spaced slice inserted at the selection (suitable for ACTION_PASTE). */
    val insertedText: String,
    /** New caret index immediately after the dictated text (before any auto-added trailing space). */
    val cursorPosition: Int,
)

/**
 * Pure-Kotlin cursor-aware text insertion planner and password-field guard for the floating voice
 * bubble. Holds no Android framework dependencies so it runs directly in JVM unit tests.
 *
 * Smart spacing rule (extending `MuniaKeyboard.commitTranscript` and `Chunking.stitch` for
 * mid-sentence insertion):
 * - A single ASCII space is inserted between the preceding text and the transcript (and between
 *   the transcript and following text) when neither adjacent character is whitespace, neither is
 *   in an unspaced CJK/Japanese script block, the left character is not opening punctuation
 *   (`(`, `[`, `{`, `“`, `‘`, `/`, `-`), and the right character is not attaching/closing
 *   punctuation (`.`, `,`, `!`, `?`, `;`, `:`, `)`, `]`, `}`, `”`, `’`).
 */
internal object FloatingTextInsertion {
    // Mirrors android.text.InputType bitmasks so JVM tests need no Android framework stubs.
    const val TYPE_MASK_CLASS = 0x0000000f
    const val TYPE_MASK_VARIATION = 0x00000ff0
    const val TYPE_CLASS_TEXT = 0x00000001
    const val TYPE_CLASS_NUMBER = 0x00000002
    const val TYPE_TEXT_VARIATION_PASSWORD = 0x00000080
    const val TYPE_TEXT_VARIATION_VISIBLE_PASSWORD = 0x00000090
    const val TYPE_TEXT_VARIATION_WEB_PASSWORD = 0x000000e0
    const val TYPE_NUMBER_VARIATION_PASSWORD = 0x00000010

    private val NO_SPACE_AFTER = setOf('(', '[', '{', '“', '‘', '/', '-')
    private val NO_SPACE_BEFORE = setOf('.', ',', '!', '?', ';', ':', ')', ']', '}', '”', '’')

    /** Custom and virtual editors can expose SET_TEXT without supporting a safe plain rewrite. */
    fun supportsPlainRewrite(
        className: CharSequence?,
        inputType: Int,
        hasSpans: Boolean,
        chromeRole: String? = null,
        multiline: Boolean = false,
        childCount: Int = 0,
    ): Boolean {
        if (className != "android.widget.EditText" || hasSpans || childCount != 0 ||
            isPasswordField(false, inputType)
        ) return false
        // Chromium exposes textarea as a multiline textField leaf with no Android input type.
        return inputType and TYPE_MASK_CLASS == TYPE_CLASS_TEXT ||
            (inputType == 0 && multiline && chromeRole == "textField")
    }

    /**
     * Returns true when a field represents a password or PIN input and must strictly refuse
     * automated voice insertion.
     */
    fun isPasswordField(isPassword: Boolean, inputType: Int = 0): Boolean {
        if (isPassword) return true
        val inputClass = inputType and TYPE_MASK_CLASS
        val variation = inputType and TYPE_MASK_VARIATION
        return when (inputClass) {
            TYPE_CLASS_TEXT -> variation == TYPE_TEXT_VARIATION_PASSWORD ||
                variation == TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == TYPE_TEXT_VARIATION_WEB_PASSWORD
            TYPE_CLASS_NUMBER -> variation == TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    /**
     * Splices [transcript] into [existingText] at `[selectionStart, selectionEnd]` using smart
     * spacing. Invalid negative selections fall back to appending at the end; reversed selections
     * are normalized; out-of-bounds indices are clamped to `0..effective.length`.
     */
    fun splice(
        existingText: String,
        selectionStart: Int,
        selectionEnd: Int,
        transcript: String,
        isShowingHintText: Boolean = false,
    ): SpliceResult {
        val effective = if (isShowingHintText) "" else existingText
        val clean = transcript.trim()
        val (rangeStart, rangeEnd) = normalizeSelection(effective.length, selectionStart, selectionEnd)
        if (clean.isEmpty()) {
            return SpliceResult(
                fullText = effective,
                insertedText = "",
                cursorPosition = rangeStart,
            )
        }
        val prefix = effective.substring(0, rangeStart)
        val suffix = effective.substring(rangeEnd)
        val leading = if (prefix.isNotEmpty() && needsSpaceBetween(prefix.last(), clean.first())) " " else ""
        val trailing = if (suffix.isNotEmpty() && needsSpaceBetween(clean.last(), suffix.first())) " " else ""
        val inserted = "$leading$clean$trailing"
        val full = "$prefix$inserted$suffix"
        val cursor = prefix.length + leading.length + clean.length
        return SpliceResult(fullText = full, insertedText = inserted, cursorPosition = cursor)
    }

    /**
     * Returns true when a single space should be placed between [left] and [right].
     */
    fun needsSpaceBetween(left: Char, right: Char): Boolean {
        if (left.isWhitespace() || right.isWhitespace()) return false
        if (left.isUnspacedScript() || right.isUnspacedScript()) return false
        if (left in NO_SPACE_AFTER || right in NO_SPACE_BEFORE) return false
        return true
    }

    private fun normalizeSelection(length: Int, selectionStart: Int, selectionEnd: Int): Pair<Int, Int> {
        if (selectionStart < 0 || selectionEnd < 0) return length to length
        val start = minOf(selectionStart, selectionEnd).coerceIn(0, length)
        val end = maxOf(selectionStart, selectionEnd).coerceIn(0, length)
        return start to end
    }

    /** Matches `Chunking.kt`'s CJK/Japanese unspaced script detection. */
    private fun Char.isUnspacedScript(): Boolean {
        val block = Character.UnicodeBlock.of(this) ?: return false
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
            block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
            block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_B ||
            block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS ||
            block == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION ||
            block == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS ||
            block == Character.UnicodeBlock.HIRAGANA ||
            block == Character.UnicodeBlock.KATAKANA
    }
}
