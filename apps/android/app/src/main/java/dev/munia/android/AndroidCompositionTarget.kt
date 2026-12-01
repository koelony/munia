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
        val snapshot = active()?.editorSnapshot(display.length, display.length) ?: return false
        return range.contains(snapshot.selection) && snapshot.containsText(range, display)
    }

    override fun apply(result: EngineResult, anchor: Int?): Boolean {
        val input = active() ?: return false
        if (!input.write(result)) return false
        val commit = result.commit ?: return true
        return anchor != null && active() === input &&
            input.confirmsInsert(anchor, commit.text + result.composition.display)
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
