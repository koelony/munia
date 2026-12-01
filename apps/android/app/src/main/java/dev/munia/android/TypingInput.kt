package dev.munia.android

import android.os.SystemClock
import android.view.KeyEvent
import android.view.inputmethod.InputConnection

/** Applies manual key actions to the current editor and keeps per-session Shift and Space state. */
internal class TypingInput(
    private val editor: KeyboardEditor,
    private val connection: () -> InputConnection?,
    private val sendKey: (Int) -> Unit,
    private val showShift: (Shift) -> Unit,
) {
    private var shiftState = ShiftState()
    private var firstSpace: FirstSpace? = null
    val revert = RevertWindow()
    var composition: CompositionSession? = null
    val isComposing get() = composition?.composition?.raw?.isNotEmpty() == true
    val shift get() = shiftState.shift

    fun dismissFollowUps() { composition?.dismissFollowUps() }

    fun tapShift() {
        endEditSequence()
        updateShift(shiftState.tap(SystemClock.uptimeMillis()))
    }

    fun lockShift() {
        endEditSequence()
        updateShift(shiftState.lock())
    }

    fun selectionChanged(selection: EditorSelection, english: Boolean) {
        if (revert.pending != null && connection()?.editorSelection() == selection) revert.selectionChanged(selection)
        if (selection.start != selection.end || selection.start != firstSpace?.cursorAfterSpace) firstSpace = null
        if (english) refreshCaps()
    }

    fun endEditSequence() {
        dismissFollowUps()
        firstSpace = null
        revert.clear()
    }

    fun moveCursor(steps: Int): Boolean {
        if (!editor.canReadForDeletion || isComposing || connection() == null) return false
        endEditSequence()
        repeat(kotlin.math.abs(steps)) {
            sendKey(if (steps < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT)
        }
        return true
    }

    fun refreshCaps() {
        updateShift(shiftState.editorCaps(connection()?.wantsCaps() == true))
    }

    fun code(text: String, letter: Boolean) {
        val session = composition
        if (session == null) commit(text, letter)
        else {
            endEditSequence()
            session.insert(text)
            afterEdit(letter, capitalize = false)
        }
    }

    fun commit(text: String, letter: Boolean = false): Boolean {
        endEditSequence()
        if (composition?.boundary(text) == true) return true
        val target = connection() ?: return false
        val committed = target.commitText(text, 1)
        if (committed) afterEdit(target, letter)
        return committed
    }

    fun space(literal: Boolean = false) {
        revert.clear()
        if (composition?.space() == true) return
        if (literal) {
            commit(" ")
            return
        }
        val target = connection() ?: return
        val now = SystemClock.uptimeMillis()
        val context = if (editor.allowDoubleSpace) {
            target.getSurroundingText(16, 0, 0)?.takeIf { it.offset >= 0 && it.selectionStart == it.selectionEnd }
        } else null
        val cursor = context?.let { it.offset + it.selectionStart } ?: -1
        val before = context?.let { it.text.subSequence(0, it.selectionStart) } ?: ""
        val replace = cursor > 0 && firstSpace?.canReplace(cursor, before, now) == true
        firstSpace = null
        if (replace && target.replaceText(cursor - 1, cursor, ". ")) {
            revert.remember(RevertEdit(cursor - 1, ". ", PreviousEdit.Text(" ")))
            afterEdit(target, letter = false)
        } else if (target.commitText(" ", 1)) {
            if (cursor >= 0 && FirstSpace.endsInWord(before)) firstSpace = FirstSpace(cursor + 1, now)
            afterEdit(target, letter = false)
        }
    }

    fun delete(allowRevert: Boolean = true) {
        dismissFollowUps()
        firstSpace = null
        val target = connection() ?: return
        val undo = revert.take()
        if (allowRevert && undo != null && target.revert(undo)) {
            afterEdit(target, letter = false)
            return
        }
        if (composition?.backspace() == true) return
        // Secure and non-text editors get the platform's normal DEL without reading their text.
        if (!editor.canReadForDeletion || !target.deletePreviousGrapheme()) sendKey(KeyEvent.KEYCODE_DEL)
        afterEdit(target, letter = false)
    }

    fun deleteWord() {
        endEditSequence()
        if (!editor.canReadForDeletion || composition?.clear() == true) return
        val target = connection() ?: return
        if (!target.deletePreviousUnit(::previousWordLength)) {
            if (!target.deletePreviousGrapheme()) sendKey(KeyEvent.KEYCODE_DEL)
        }
        afterEdit(target, letter = false)
    }

    private fun InputConnection.revert(edit: RevertEdit) = when (val previous = edit.previous) {
        is PreviousEdit.Code -> composition?.restore(edit, previous.raw) == true
        is PreviousEdit.Text -> {
            val context = getSurroundingText(edit.committed.length, 0, 0)
            if (context == null || context.offset < 0) false
            else {
                val selection = EditorSelection(context.offset + context.selectionStart, context.offset + context.selectionEnd)
                edit.matches(selection, context.text.subSequence(0, context.selectionStart)) &&
                    replaceText(edit.start, edit.end, previous.text)
            }
        }
    }

    fun enter() {
        endEditSequence()
        if (composition?.enter() == true) return
        when (val command = editor.enter) {
            EnterCommand.Newline -> commit("\n")
            EnterCommand.EnterKey -> sendKey(KeyEvent.KEYCODE_ENTER)
            is EnterCommand.Action -> connection()?.performEditorAction(command.id)
        }
    }

    private fun afterEdit(target: InputConnection, letter: Boolean) = afterEdit(letter, target.wantsCaps())

    private fun afterEdit(letter: Boolean, capitalize: Boolean) {
        updateShift(shiftState.afterEdit(letter, capitalize))
    }

    private fun InputConnection.wantsCaps() =
        composition == null && editor.capsFlags != 0 && editor.shouldAutoCap(getCursorCapsMode(editor.capsFlags))

    private fun updateShift(next: ShiftState) {
        if (next.shift != shiftState.shift) showShift(next.shift)
        shiftState = next
    }
}

private fun InputConnection.replaceText(start: Int, end: Int, text: String): Boolean {
    beginBatchEdit()
    try {
        if (!setSelection(start, end)) return false
        if (commitText(text, 1)) return true
        setSelection(end, end)
        return false
    } finally {
        endBatchEdit()
    }
}

private fun InputConnection.deletePreviousGrapheme() = deletePreviousUnit(::lastGraphemeLength)

private fun InputConnection.deletePreviousUnit(lengthOf: (CharSequence) -> Int): Boolean {
    if (!getSelectedText(0).isNullOrEmpty()) return commitText("", 1)
    // A context starting mid-cluster can misidentify the boundary. Expand an ambiguous window.
    for (limit in listOf(128, 1024, 4096)) {
        val before = getTextBeforeCursor(limit, 0) ?: return false
        val length = lengthOf(before)
        if (length == 0) return false
        if (before.length < limit || length < before.length) return deleteSurroundingText(length, 0)
    }
    return false
}
