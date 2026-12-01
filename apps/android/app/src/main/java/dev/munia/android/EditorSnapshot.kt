package dev.munia.android

import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.SurroundingText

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
                !validSelection(text, start, end)
            ) return null
            return EditorSnapshot(text, offset, start, end)
        }
    }
}

private fun validSelection(text: CharSequence, start: Int, end: Int) =
    start in 0..text.length && end in 0..text.length

private fun SurroundingText.absoluteSnapshot() = EditorSnapshot.from(text, offset, selectionStart, selectionEnd)

internal fun InputConnection.editorSnapshot(before: Int = 0, after: Int = 0): EditorSnapshot? =
    getSurroundingText(before, after, 0)?.absoluteSnapshot() ?: extractedSnapshot(before, after)

private fun InputConnection.extractedSnapshot(before: Int, after: Int): EditorSnapshot? {
    val request = ExtractedTextRequest().apply {
        hintMaxChars = (before.toLong() + after).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
    val extracted = getExtractedText(request, 0) ?: return null
    if (extracted.partialStartOffset >= 0) return null
    return EditorSnapshot.from(extracted.text, extracted.startOffset, extracted.selectionStart, extracted.selectionEnd)
        ?.window(before, after)
}

internal data class DeletionWindow(val beforeCursor: CharSequence, val collapsed: Boolean, val atDocumentStart: Boolean)

/** Voice repeats can use known relative selection bounds without trusting the left edge. */
internal fun InputConnection.deletionWindow(before: Int, allowRelative: Boolean): DeletionWindow? {
    val surrounding = getSurroundingText(before, 0, 0)
    val absolute = surrounding?.absoluteSnapshot() ?: extractedSnapshot(before, 0)
    if (absolute != null) return DeletionWindow(absolute.beforeCursor, absolute.collapsed, absolute.offset == 0)
    if (!allowRelative || surrounding == null || surrounding.offset != -1) return null
    val (start, end) = surrounding.selectionStart to surrounding.selectionEnd
    val text = surrounding.text
    if (!validSelection(text, start, end)) return null
    return DeletionWindow(text.subSequence(0, minOf(start, end)), start == end, atDocumentStart = false)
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
