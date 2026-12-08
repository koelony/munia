package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingBubbleInputTest {
    @Test fun sameEditorRestartPreservesTheSessionButAnotherChatDoesNot() {
        val sessions = BubbleInputSessions()
        sessions.start("example.editor", 1, restarting = false)
        val original = sessions.target
        assertNull(sessions.rejection(original))
        sessions.start("example.editor", 1, restarting = true)
        assertNull(sessions.rejection(original))
        sessions.start("example.editor", 1, restarting = false)
        assertEquals("input_session_changed", sessions.rejection(original))
        sessions.finish()
        assertFalse(sessions.active)
        assertEquals("input_session_changed", sessions.rejection(original))
    }

    @Test fun aPasswordOrDifferentPackageCannotInheritARestartingSession() {
        val sessions = BubbleInputSessions()
        sessions.start("example.editor", 1, restarting = false)
        val original = sessions.target
        sessions.start("example.editor", 1 or FloatingTextInsertion.TYPE_TEXT_VARIATION_WEB_PASSWORD, restarting = true)
        assertEquals("password", sessions.rejection(original))
        sessions.start("example.other", 1, restarting = true)
        assertEquals("package_changed", sessions.rejection(original))
    }

    @Test fun currentSurroundingTextProvidesSpacingAndVerifiesTheCommittedSlice() {
        assertEquals(" draft ", BubbleSurroundingText("AB", 1, 1).space("draft"))
        assertEquals(" draft ", BubbleSurroundingText("AselectedB", 9, 1).space("draft"))
        assertEquals("稿", BubbleSurroundingText("上下", 1, 1).space("稿"))
        assertTrue(BubbleSurroundingText("A draft B", 8, 8).confirms(" draft "))
        assertFalse(BubbleSurroundingText("A draft B", 4, 8).confirms(" draft "))
    }
}
