package dev.munia.android

/**
 * Delivery strategy chosen for inserting a transcript into the currently focused field.
 */
internal enum class InsertionStrategy {
    /** Replace the full node text via ACTION_SET_TEXT and advance the caret via ACTION_SET_SELECTION. */
    SET_TEXT,
    /** Copy the context-spaced chunk to clipboard, invoke ACTION_PASTE, and restore the prior clipboard. */
    PASTE_FALLBACK,
    /** Do not mutate the target node; copy the clean transcript to clipboard for manual paste. */
    CLIPBOARD_ONLY,
    /** Strictly refuse insertion (for example, password/secure fields or blank transcripts). */
    REFUSED,
}

/**
 * Why [FloatingTextInsertion.plan] refused insertion.
 */
internal enum class InsertionRefusalReason {
    PASSWORD_FIELD,
    EMPTY_TRANSCRIPT,
}

/**
 * Snapshot of the active input field extracted from an `AccessibilityNodeInfo`.
 *
 * When [isShowingHintText] is true, Android populates `AccessibilityNodeInfo.text` with the hint
 * placeholder rather than user text, so [FloatingTextInsertion] treats the field as empty.
 */
internal data class InsertionTarget(
    val text: String = "",
    val isShowingHintText: Boolean = false,
    val selectionStart: Int = -1,
    val selectionEnd: Int = -1,
    val isEditable: Boolean = true,
    val isPassword: Boolean = false,
    val inputType: Int = 0,
    val supportsSetText: Boolean = true,
    val supportsPaste: Boolean = true,
)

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
 * Complete insertion decision and payload produced by [FloatingTextInsertion.plan].
 */
internal data class InsertionPlan(
    val strategy: InsertionStrategy,
    /** Full field text for [InsertionStrategy.SET_TEXT]; empty when refused. */
    val fullText: String,
    /** Context-spaced text for [InsertionStrategy.PASTE_FALLBACK]; empty when refused. */
    val pasteText: String,
    /** Clean trimmed transcript for [InsertionStrategy.CLIPBOARD_ONLY]; empty when refused. */
    val clipboardText: String,
    /** Target caret offset after [InsertionStrategy.SET_TEXT]; 0 when refused. */
    val cursorPosition: Int,
    val refusalReason: InsertionRefusalReason? = null,
) {
    val allowed: Boolean get() = strategy != InsertionStrategy.REFUSED
}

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

    fun isPasswordField(target: InsertionTarget): Boolean =
        isPasswordField(target.isPassword, target.inputType)

    /**
     * Plans how to insert [transcript] into [target] (or null if no focused field is available).
     *
     * Routing priority:
     * 1. Blank transcript -> [InsertionStrategy.REFUSED] (`EMPTY_TRANSCRIPT`).
     * 2. Password/secure field -> [InsertionStrategy.REFUSED] (`PASSWORD_FIELD`).
     * 3. Null or non-editable target -> [InsertionStrategy.CLIPBOARD_ONLY].
     * 4. Editable target supporting `ACTION_SET_TEXT` -> [InsertionStrategy.SET_TEXT].
     * 5. Editable target supporting `ACTION_PASTE` -> [InsertionStrategy.PASTE_FALLBACK].
     * 6. Otherwise -> [InsertionStrategy.CLIPBOARD_ONLY].
     */
    fun plan(target: InsertionTarget?, transcript: String): InsertionPlan {
        val clean = transcript.trim()
        if (clean.isEmpty()) {
            return InsertionPlan(
                strategy = InsertionStrategy.REFUSED,
                fullText = "",
                pasteText = "",
                clipboardText = "",
                cursorPosition = 0,
                refusalReason = InsertionRefusalReason.EMPTY_TRANSCRIPT,
            )
        }
        if (target == null) {
            return InsertionPlan(
                strategy = InsertionStrategy.CLIPBOARD_ONLY,
                fullText = clean,
                pasteText = clean,
                clipboardText = clean,
                cursorPosition = clean.length,
            )
        }
        if (isPasswordField(target)) {
            return InsertionPlan(
                strategy = InsertionStrategy.REFUSED,
                fullText = "",
                pasteText = "",
                clipboardText = "",
                cursorPosition = 0,
                refusalReason = InsertionRefusalReason.PASSWORD_FIELD,
            )
        }
        if (!target.isEditable) {
            return InsertionPlan(
                strategy = InsertionStrategy.CLIPBOARD_ONLY,
                fullText = clean,
                pasteText = clean,
                clipboardText = clean,
                cursorPosition = clean.length,
            )
        }
        val spliced = splice(
            existingText = target.text,
            selectionStart = target.selectionStart,
            selectionEnd = target.selectionEnd,
            transcript = clean,
            isShowingHintText = target.isShowingHintText,
        )
        val strategy = when {
            target.supportsSetText -> InsertionStrategy.SET_TEXT
            target.supportsPaste -> InsertionStrategy.PASTE_FALLBACK
            else -> InsertionStrategy.CLIPBOARD_ONLY
        }
        return InsertionPlan(
            strategy = strategy,
            fullText = spliced.fullText,
            pasteText = spliced.insertedText,
            clipboardText = clean,
            cursorPosition = spliced.cursorPosition,
        )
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
     * Selects the fallback strategy when executing [failed] returned false at runtime.
     */
    fun fallbackAfterFailure(failed: InsertionStrategy, supportsPaste: Boolean): InsertionStrategy = when (failed) {
        InsertionStrategy.SET_TEXT -> if (supportsPaste) InsertionStrategy.PASTE_FALLBACK else InsertionStrategy.CLIPBOARD_ONLY
        InsertionStrategy.PASTE_FALLBACK -> InsertionStrategy.CLIPBOARD_ONLY
        InsertionStrategy.CLIPBOARD_ONLY -> InsertionStrategy.CLIPBOARD_ONLY
        InsertionStrategy.REFUSED -> InsertionStrategy.REFUSED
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
