package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingBubbleInputTest {
    private fun editor(packageName: String = "example.editor", inputType: Int = 1) =
        BubbleEditorIdentity(packageName, 47, null, inputType, 0, null)

    @Test fun sameEditorRestartPreservesTheSessionButAnotherChatDoesNot() {
        val sessions = BubbleInputSessions()
        sessions.start(editor(), restarting = false)
        val original = sessions.target
        assertNull(sessions.rejection(original))
        sessions.start(editor(), restarting = true)
        assertNull(sessions.rejection(original))
        sessions.start(editor(), restarting = false)
        assertEquals("input_session_changed", sessions.rejection(original))
        sessions.finish()
        assertFalse(sessions.active)
        assertEquals("input_session_changed", sessions.rejection(original))
    }

    @Test fun aPasswordOrDifferentPackageCannotInheritARestartingSession() {
        val sessions = BubbleInputSessions()
        sessions.start(editor(), restarting = false)
        val original = sessions.target
        sessions.start(editor(inputType = 1 or FloatingTextInsertion.TYPE_TEXT_VARIATION_WEB_PASSWORD), restarting = true)
        assertEquals("password", sessions.rejection(original))
        sessions.start(editor("example.other"), restarting = true)
        assertEquals("package_changed", sessions.rejection(original))
    }

    @Test fun chromeRestartCanSwitchVirtualNodesWithinTheSameNativeEditor() {
        val sessions = BubbleInputSessions()
        sessions.start(editor(), restarting = false)
        val input = BubbleField(4, "example.editor", "input")
        val textarea = input.copy(node = "textarea")
        val take = BubbleInputDestination(sessions.target, input, input.window, input.owner)
        sessions.start(editor(), restarting = true)
        assertNull(sessions.rejection(take.session))
        assertEquals("focused_editor_changed", take.rejection(sessions, textarea))
        assertEquals("focused_editor_changed", take.rejection(sessions, input))
        assertEquals("focused_editor_changed", take.rejection(sessions, null))
    }

    @Test fun unknownFocusOnlyAllowsDeliveryWhenNoInputRestarted() {
        val sessions = BubbleInputSessions().apply { start(editor(), restarting = false) }
        val field = BubbleField(4, "example.editor", "input")
        val known = BubbleInputDestination(sessions.target, field, field.window, field.owner)
        val unknown = BubbleInputDestination<String>(sessions.target, null, field.window, field.owner)
        assertNull(known.rejection(sessions, null))
        assertNull(unknown.rejection(sessions, field))
        sessions.start(editor(), restarting = true)
        assertEquals("editor_unknown_after_restart", known.rejection(sessions, null))
        assertEquals("editor_unknown_after_restart", unknown.rejection(sessions, field))
        assertNull(known.rejection(sessions, field))
    }

    @Test fun transientEditorMetadataChangeAndRestartDuringSpacingAreRejections() {
        val sessions = BubbleInputSessions().apply { start(editor(), restarting = false) }
        val field = BubbleField(4, "example.editor", "input")
        val take = BubbleInputDestination(sessions.target, field, field.window, field.owner)
        sessions.start(editor().copy(fieldName = "second editor"), restarting = true)
        take.observeSession(sessions)
        sessions.start(editor(), restarting = true)
        assertEquals("editor_info_changed", take.rejection(sessions, field))

        val next = BubbleInputDestination(sessions.target, field, field.window, field.owner)
        val beforeQuery = sessions.target.restartCount
        sessions.start(editor(), restarting = true)
        assertEquals("input_restarted_during_query", next.rejection(sessions, field, beforeQuery))
    }

    @Test fun compareTheSavedWindowAndPaneTitlesWithoutPenalizingMissingTitles() {
        val sessions = BubbleInputSessions().apply { start(editor(), restarting = false) }
        val field = BubbleField(4, "example.editor", "compose")
        val original = BubbleEditorWindow(4, "Messages")
        val path = listOf("First chat", "Threads")
        val take = BubbleInputDestination(sessions.target, field, field.window, field.owner, original, path)
        take.observeWindowTitle(original)
        take.observeWindowTitle(original.copy(title = null))
        assertNull(take.observePanePath(path))
        assertNull(take.observePanePath(null))
        assertNull(take.rejection(sessions, field))
        assertEquals("editor_pane_changed", take.observePanePath(listOf("Second chat", "Threads")))
        assertEquals("editor_pane_changed", take.observePanePath(path))

        val untitled = BubbleInputDestination(sessions.target, field, field.window, field.owner, original, emptyList())
        assertNull(untitled.observePanePath(null))
        assertEquals("editor_pane_changed", untitled.observePanePath(listOf("Second chat")))

        val next = BubbleInputDestination(sessions.target, field, field.window, field.owner, original)
        next.observeWindowTitle(original.copy(title = "Different page"))
        assertEquals("editor_window_title_changed", next.rejection(sessions, field))
    }

    @Test fun currentSurroundingTextProvidesSpacingAndVerifiesTheCommittedSlice() {
        assertEquals(" draft ", BubbleSurroundingText("AB", 1, 1).space("draft"))
        assertEquals(" draft ", BubbleSurroundingText("AselectedB", 9, 1).space("draft"))
        assertEquals("稿", BubbleSurroundingText("上下", 1, 1).space("稿"))
        assertTrue(BubbleSurroundingText("A draft B", 8, 8).confirms(" draft "))
        assertFalse(BubbleSurroundingText("A draft B", 4, 8).confirms(" draft "))
    }
}
