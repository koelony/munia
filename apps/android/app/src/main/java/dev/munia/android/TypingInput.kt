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
        composition?.endEditSequence()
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

    fun commit(text: String, letter: Boolean = false, verify: Boolean = false): Boolean {
        endEditSequence()
        composition?.boundary(text, verifyCommit = verify)?.let {
            return if (verify) it == EditorWrite.CONFIRMED else it != EditorWrite.REJECTED
        }
        val target = connection() ?: return false
        val anchor = if (verify) target.editorSelection()?.let { minOf(it.start, it.end) } else null
        if (!target.commitText(text, 1)) return false
        afterEdit(target, letter)
        return !verify || anchor != null && connection() === target && target.confirmsInsert(anchor, text)
    }

    fun insertEmoji(emoji: String, recentsEligible: Boolean, remember: (String) -> Unit) {
        if (commit(emoji, verify = recentsEligible) && recentsEligible) remember(emoji)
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
            target.editorSnapshot(before = 16)?.takeIf { it.collapsed }
        } else null
        val cursor = context?.selection?.start ?: -1
        val before = context?.beforeCursor ?: ""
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
        composition?.endEditSequence()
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
        if (!target.deletePreviousWord()) sendKey(KeyEvent.KEYCODE_DEL)
        afterEdit(target, letter = false)
    }

    private fun InputConnection.revert(edit: RevertEdit) = when (val previous = edit.previous) {
        is PreviousEdit.Code -> composition?.restore(edit, previous.raw) == true
        is PreviousEdit.Text -> {
            val snapshot = editorSnapshot(before = edit.committed.length)
            snapshot != null && edit.matches(snapshot.selection, snapshot.beforeCursor) &&
                replaceText(edit.start, edit.end, previous.text)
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
