package dev.munia.android

import android.text.InputType
import android.view.inputmethod.EditorInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TypingEditsTest {
    @Test fun oneShotShiftSurvivesNonLettersAndIsConsumedByALetter() {
        val upper = ShiftState().tap(10)
        assertEquals("É", upper.shift.letter("é"))
        val afterDigit = upper.afterEdit(letter = false, capitalize = false)
        assertEquals(Shift.ONE_SHOT, afterDigit.shift)
        assertEquals(Shift.LOWER, afterDigit.afterEdit(letter = true, capitalize = false).shift)
    }

    @Test fun doubleTapAndHoldLockCapsUntilUnlocked() {
        val doubleTap = ShiftState().tap(20).tap(270)
        for (locked in listOf(doubleTap, ShiftState().lock())) {
            assertEquals(Shift.LOCKED, locked.shift)
            assertEquals(Shift.LOCKED, locked.afterEdit(letter = true, capitalize = false).shift)
            assertEquals(Shift.LOWER, locked.tap(600).shift)
        }
        assertEquals(Shift.LOWER, ShiftState().tap(20).tap(600).shift)
    }

    @Test fun autoCapFollowsCursorUntilManuallyOverridden() {
        val auto = ShiftState().editorCaps(true)
        assertEquals(Shift.AUTO, auto.shift)
        assertEquals(Shift.LOWER, auto.editorCaps(false).shift)
        assertEquals(Shift.LOWER, auto.afterEdit(letter = true, capitalize = false).shift)
        assertEquals(Shift.AUTO, auto.afterEdit(letter = false, capitalize = true).shift)
        val manualLower = auto.tap(100)
        assertEquals(Shift.LOWER, manualLower.editorCaps(true).shift)
        assertEquals(Shift.AUTO, manualLower.afterEdit(letter = true, capitalize = true).shift)
    }

    @Test fun fieldPolicyHonorsOnlyRelevantCapsAndSpaceFlags() {
        val caps = InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        fun editor(variation: Int) = KeyboardEditor.from(InputType.TYPE_CLASS_TEXT or caps or variation, 0)
        val plain = editor(InputType.TYPE_TEXT_VARIATION_NORMAL)
        assertEquals(caps, plain.capsFlags)
        assertTrue(plain.allowDoubleSpace)
        assertTrue(plain.shouldAutoCap(InputType.TYPE_TEXT_FLAG_CAP_WORDS))
        assertFalse(plain.shouldAutoCap(0))
        for (variation in listOf(
            InputType.TYPE_TEXT_VARIATION_URI,
            InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        )) {
            assertEquals(0, editor(variation).capsFlags)
            assertFalse(editor(variation).allowDoubleSpace)
            assertFalse(editor(variation).shouldAutoCap(caps))
        }
    }

    @Test fun standardEnterActionsUseMaskedIdAndDisplayLabel() {
        for ((id, label) in listOf(
            EditorInfo.IME_ACTION_GO to "Go",
            EditorInfo.IME_ACTION_SEARCH to "Search",
            EditorInfo.IME_ACTION_SEND to "Send",
            EditorInfo.IME_ACTION_NEXT to "Next",
            EditorInfo.IME_ACTION_PREVIOUS to "Previous",
            EditorInfo.IME_ACTION_DONE to "Done",
        )) {
            assertEquals(EnterCommand.Action(id, label), EnterCommand.from(
                InputType.TYPE_CLASS_TEXT, id or EditorInfo.IME_FLAG_NO_EXTRACT_UI,
            ))
        }
    }

    @Test fun enterHandlesNewlineCustomAndUnspecifiedActions() {
        val type = InputType.TYPE_CLASS_TEXT
        assertEquals(EnterCommand.Newline, EnterCommand.from(
            type or InputType.TYPE_TEXT_FLAG_MULTI_LINE, EditorInfo.IME_ACTION_SEND,
        ))
        assertEquals(EnterCommand.Newline, EnterCommand.from(
            type, EditorInfo.IME_FLAG_NO_ENTER_ACTION or EditorInfo.IME_ACTION_DONE,
        ))
        assertEquals(EnterCommand.Action(128, "Apply"), EnterCommand.from(type, 0, "Apply", 128))
        assertEquals(EnterCommand.EnterKey, EnterCommand.from(type, EditorInfo.IME_ACTION_NONE))
    }

    @Test fun doubleSpaceRequiresMatchingCursorTimeAndWordBoundary() {
        val first = FirstSpace(8, 50)
        assertTrue(first.canReplace(8, "content ", 200))
        assertTrue(first.canReplace(8, "cafe\u0301 ", 200))
        assertFalse(first.canReplace(9, "content ", 200))
        assertFalse(first.canReplace(8, "content ", 600))
        assertFalse(first.canReplace(8, "content. ", 200))
        assertFalse(first.canReplace(8, "content  ", 200))
        assertFalse(first.canReplace(8, " ", 200))
        assertFalse(first.canReplace(8, "emoji 🙂 ", 200))
    }

    @Test fun backspaceUsesWholeSurrogatesAndExtendedGraphemes() {
        for (cluster in listOf("𠮷", "👩🏽‍💻", "👨‍👩‍👧‍👦", "🇭🇰", "1️⃣", "e\u0301", "\r\n")) {
            assertEquals(cluster, cluster.length, lastGraphemeLength("word" + cluster))
        }
        assertEquals(1, lastGraphemeLength("👩🏽‍💻!"))
        assertEquals(0, lastGraphemeLength(""))
    }
}
