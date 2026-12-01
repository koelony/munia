package dev.munia.android

internal sealed interface PreviousEdit {
    data class Code(val raw: String) : PreviousEdit
    data class Text(val text: String) : PreviousEdit
}

internal data class RevertEdit(val start: Int, val committed: String, val previous: PreviousEdit) {
    val end get() = start + committed.length
    val selection get() = EditorSelection(end, end)
    val range get() = CompositionRange(start, end)

    fun matches(selection: EditorSelection?, before: CharSequence?) =
        selection == this.selection && before?.endsWith(committed) == true
}

/** One previously committed edit, valid until the next key or verified cursor move. */
internal class RevertWindow {
    var pending: RevertEdit? = null
        private set

    fun remember(edit: RevertEdit) { pending = edit }

    fun clear() { pending = null }

    fun selectionChanged(selection: EditorSelection) {
        if (pending?.selection != selection) clear()
    }

    fun take(): RevertEdit? = pending.also { clear() }
}
