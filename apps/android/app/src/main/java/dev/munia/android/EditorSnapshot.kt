package dev.munia.android

import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection

/** Text and selection from the same editor query, with a known absolute origin. */
internal class EditorSnapshot private constructor(
    val text: CharSequence,
    val offset: Int,
    private val start: Int,
    private val end: Int,
) {
    val selection get() = EditorSelection(offset + start, offset + end)
    val collapsed get() = start == end
    val beforeCursor get() = text.subSequence(0, minOf(start, end))

    fun covers(range: CompositionRange) =
        range.start >= offset && range.end >= range.start && range.end <= offset + text.length

    fun containsText(range: CompositionRange, expected: CharSequence) =
        covers(range) && text.subSequence(range.start - offset, range.end - offset).contentEquals(expected)

    fun window(before: Int, after: Int): EditorSnapshot {
        val left = (minOf(start, end) - before).coerceAtLeast(0)
        val right = (maxOf(start, end).toLong() + after).coerceAtMost(text.length.toLong()).toInt()
        return EditorSnapshot(text.subSequence(left, right), offset + left, start - left, end - left)
    }

    companion object {
        fun from(text: CharSequence?, offset: Int, start: Int, end: Int): EditorSnapshot? {
            if (text == null || offset !in 0..Int.MAX_VALUE - text.length ||
                start !in 0..text.length || end !in 0..text.length
            ) return null
            return EditorSnapshot(text, offset, start, end)
        }
    }
}

internal fun InputConnection.editorSnapshot(before: Int = 0, after: Int = 0): EditorSnapshot? {
    getSurroundingText(before, after, 0)?.let {
        EditorSnapshot.from(it.text, it.offset, it.selectionStart, it.selectionEnd)?.let { known -> return known }
    }
    val request = ExtractedTextRequest().apply {
        hintMaxChars = (before.toLong() + after).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
    val extracted = getExtractedText(request, 0) ?: return null
    if (extracted.partialStartOffset >= 0) return null
    return EditorSnapshot.from(extracted.text, extracted.startOffset, extracted.selectionStart, extracted.selectionEnd)
        ?.window(before, after)
}

internal fun InputConnection.editorSelection() = editorSnapshot()?.selection

/** A successful IPC call can still be rejected or truncated by the editor. */
internal fun InputConnection.confirmsInsert(start: Int, expected: String): Boolean {
    if (start > Int.MAX_VALUE - expected.length) return false
    val end = start + expected.length
    val snapshot = editorSnapshot(before = expected.length) ?: return false
    return snapshot.selection == EditorSelection(end, end) &&
        snapshot.containsText(CompositionRange(start, end), expected)
}
