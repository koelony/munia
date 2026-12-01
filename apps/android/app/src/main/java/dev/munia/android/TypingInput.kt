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
    var composition: CompositionSession? = null
    val isComposing get() = composition?.composition?.raw?.isNotEmpty() == true
    val shift get() = shiftState.shift

    fun dismissFollowUps() { composition?.dismissFollowUps() }

    fun tapShift() {
        dismissFollowUps()
        updateShift(shiftState.tap(SystemClock.uptimeMillis()))
    }

    fun lockShift() {
        dismissFollowUps()
        updateShift(shiftState.lock())
    }

    fun selectionChanged(start: Int, end: Int) {
        if (start != end || start != firstSpace?.cursorAfterSpace) firstSpace = null
        refreshCaps()
    }

    fun resetSpace() { firstSpace = null }

    fun refreshCaps() {
        updateShift(shiftState.editorCaps(connection()?.wantsCaps() == true))
    }

    fun code(text: String, letter: Boolean) {
        val session = composition
        if (session == null) commit(text, letter)
        else {
            resetSpace()
            session.insert(text)
            afterEdit(letter, capitalize = false)
        }
    }

    fun commit(text: String, letter: Boolean = false) {
        if (composition?.boundary(text) == true) return
        firstSpace = null
        val target = connection() ?: return
        if (target.commitText(text, 1)) afterEdit(target, letter)
    }

    fun space(literal: Boolean = false) {
        if (composition?.space() == true) return
        if (literal) return commit(" ")
        val target = connection() ?: return
        val now = SystemClock.uptimeMillis()
        val context = if (editor.allowDoubleSpace) {
            target.getSurroundingText(16, 0, 0)?.takeIf { it.offset >= 0 && it.selectionStart == it.selectionEnd }
        } else null
        val cursor = context?.let { it.offset + it.selectionStart } ?: -1
        val before = context?.let { it.text.subSequence(0, it.selectionStart) } ?: ""
        val replace = cursor > 0 && firstSpace?.canReplace(cursor, before, now) == true
        firstSpace = null
        if (replace && target.replaceSpace(cursor)) {
            afterEdit(target, letter = false)
        } else if (target.commitText(" ", 1)) {
            if (cursor >= 0 && FirstSpace.endsInWord(before)) firstSpace = FirstSpace(cursor + 1, now)
            afterEdit(target, letter = false)
        }
    }

    fun delete() {
        if (composition?.backspace() == true) return
        firstSpace = null
        val target = connection() ?: return
        // Secure and non-text editors get the platform's normal DEL without reading their text.
        if (!editor.canReadForDeletion || !target.deletePreviousGrapheme()) sendKey(KeyEvent.KEYCODE_DEL)
        afterEdit(target, letter = false)
    }

    fun enter() {
        if (composition?.enter() == true) return
        firstSpace = null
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

private fun InputConnection.replaceSpace(cursor: Int): Boolean {
    beginBatchEdit()
    try {
        if (!setSelection(cursor - 1, cursor)) return false
        if (commitText(". ", 1)) return true
        setSelection(cursor, cursor)
        return false
    } finally {
        endBatchEdit()
    }
}

private fun InputConnection.deletePreviousGrapheme(): Boolean {
    if (!getSelectedText(0).isNullOrEmpty()) return commitText("", 1)
    // A context starting mid-cluster can misidentify the boundary. Expand an ambiguous window.
    for (limit in listOf(128, 1024, 4096)) {
        val before = getTextBeforeCursor(limit, 0) ?: return false
        val length = lastGraphemeLength(before)
        if (length == 0) return false
        if (before.length < limit || length < before.length) return deleteSurroundingText(length, 0)
    }
    return false
}
