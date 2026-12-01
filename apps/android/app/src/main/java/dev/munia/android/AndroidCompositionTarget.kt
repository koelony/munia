package dev.munia.android

import android.text.Spanned
import android.view.inputmethod.InputConnection

/** Every operation uses the connection captured at editor-session start. */
internal class AndroidCompositionTarget(
    private val bound: InputConnection,
    private val current: () -> InputConnection?,
) : CompositionTarget {
    private fun active() = bound.takeIf { current() === bound }

    override fun selection() = active()?.editorSelection()

    override fun matches(range: CompositionRange, display: String, selection: EditorSelection?): Boolean? {
        val input = active() ?: return false
        val snapshot = input.editorSnapshot(display.length, display.length) ?: return null
        if (selection != null && snapshot.selection != selection) return false
        if (!range.contains(snapshot.selection)) return false
        return if (snapshot.covers(range)) snapshot.containsText(range, display) else null
    }

    override fun hasComposingSpan(range: CompositionRange, display: String): Boolean {
        val input = active() ?: return false
        val styled = input.getSurroundingText(display.length, display.length, InputConnection.GET_TEXT_WITH_STYLES)
            ?: return false
        val snapshot = EditorSnapshot.from(styled.text, styled.offset, styled.selectionStart, styled.selectionEnd)
            ?: return false
        val text = snapshot.text as? Spanned ?: return false
        if (active() !== input || !range.contains(snapshot.selection) || !snapshot.containsText(range, display)) return false
        val start = range.start - snapshot.offset
        val end = range.end - snapshot.offset
        return text.getSpans(start, end, Any::class.java).any { span ->
            text.getSpanFlags(span) and Spanned.SPAN_COMPOSING != 0 &&
                text.getSpanStart(span) == start && text.getSpanEnd(span) == end
        }
    }

    override fun apply(result: EngineResult, anchor: Int?, verifyCommit: Boolean): EditorWrite {
        val input = active() ?: return EditorWrite.REJECTED
        val expected = if (verifyCommit) result.commit?.let { it.text + result.composition.display } else null
        val before = if (anchor != null && expected != null) {
            input.editorSnapshot(expected.length, expected.length)
        } else null
        if (active() !== input || !input.write(result)) return EditorWrite.REJECTED
        if (anchor == null || expected == null) return EditorWrite.SUBMITTED
        return input.commitOutcome(anchor, expected, before)
    }

    private fun InputConnection.commitOutcome(start: Int, expected: String, before: EditorSnapshot?): EditorWrite {
        if (start > Int.MAX_VALUE - expected.length) return EditorWrite.REJECTED
        val end = start + expected.length
        val range = CompositionRange(start, end)
        val after = editorSnapshot(before = expected.length)
        if (active() !== this) return EditorWrite.REJECTED
        if (after == null) return EditorWrite.SUBMITTED
        if (after.selection != EditorSelection(end, end)) return EditorWrite.REJECTED
        if (!after.covers(range)) return EditorWrite.SUBMITTED
        if (!after.containsText(range, expected)) return EditorWrite.REJECTED
        // A no-op and a commit of the same displayed text can look identical here.
        // Wait for the editor to report the new composing range in that case.
        if (before == null || before.containsText(range, expected) ||
            before.selection == after.selection && !before.covers(range)
        ) return EditorWrite.SUBMITTED
        return EditorWrite.CONFIRMED
    }

    private fun InputConnection.write(result: EngineResult): Boolean {
        val commit = result.commit
        val display = result.composition.display
        beginBatchEdit()
        try {
            if (commit != null && !commitText(commit.text, 1)) return false
            if (display.isNotEmpty()) return setComposingText(display, 1)
            return commit != null || commitText("", 1)
        } finally {
            endBatchEdit()
        }
    }

    override fun replace(range: CompositionRange, result: EngineResult): Boolean {
        val input = active() ?: return false
        input.beginBatchEdit()
        try {
            if (!input.setComposingRegion(range.start, range.end)) return false
            if (input.write(result)) return true
            input.finishComposingText()
            return false
        } finally {
            input.endBatchEdit()
        }
    }

    override fun finish() {
        active()?.finishComposingText()
    }
}
