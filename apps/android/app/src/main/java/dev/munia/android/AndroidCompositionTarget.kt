package dev.munia.android

import android.view.inputmethod.InputConnection

/** Every operation uses the connection captured at input-view start. */
internal class AndroidCompositionTarget(
    private val bound: InputConnection,
    private val current: () -> InputConnection?,
) : CompositionTarget {
    private fun active() = bound.takeIf { current() === bound }

    override fun selection() = active()?.editorSelection()

    override fun matches(range: CompositionRange, display: String): Boolean {
        val context = active()?.getSurroundingText(display.length, display.length, 0) ?: return false
        val selection = EditorSelection(context.offset + context.selectionStart, context.offset + context.selectionEnd)
        val start = range.start - context.offset
        val end = range.end - context.offset
        return context.offset >= 0 && range.contains(selection) && start >= 0 && end <= context.text.length &&
            context.text.subSequence(start, end).toString() == display
    }

    override fun apply(result: EngineResult): Boolean {
        val input = active() ?: return false
        val commit = result.commit
        val display = result.composition.display
        input.beginBatchEdit()
        try {
            if (commit != null && !input.commitText(commit.text, 1)) return false
            if (display.isNotEmpty()) return input.setComposingText(display, 1)
            return commit != null || input.commitText("", 1)
        } finally {
            input.endBatchEdit()
        }
    }

    override fun replace(range: CompositionRange, result: EngineResult): Boolean {
        val input = active() ?: return false
        input.beginBatchEdit()
        try {
            if (!input.setComposingRegion(range.start, range.end)) return false
            if (apply(result)) return true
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


internal fun InputConnection.editorSelection(): EditorSelection? {
    val context = getSurroundingText(0, 0, 0) ?: return null
    if (context.offset < 0) return null
    return EditorSelection(context.offset + context.selectionStart, context.offset + context.selectionEnd)
}
