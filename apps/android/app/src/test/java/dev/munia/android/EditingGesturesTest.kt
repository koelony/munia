package dev.munia.android

import org.junit.Assert.*
import org.junit.Test

class EditingGesturesTest {
    @Test fun wordDeletionHandlesWhitespaceApostrophesAndCombiningMarks() {
        deleted("say hello  ", "hello  ")
        deleted("say don't", "don't")
        deleted("say Cafe\u0301", "Cafe\u0301")
        deleted("end. ", ". ")
        deleted("  ", "  ")
        deleted("", "")
    }

    @Test fun wordDeletionStopsAtCjkPunctuationAndScriptBoundaries() {
        deleted("喂，𠵱家返工  ", "𠵱家返工  ")
        deleted("食飯 send個file", "file")
        deleted("食飯 send個", "個")
        deleted("食飯 send", "send")
        deleted("我哋。", "。")
    }

    @Test fun wordDeletionPreservesWholeEmojiClusters() {
        for (cluster in listOf("👩🏽‍💻", "🇭🇰", "1️⃣")) {
            deleted("a$cluster", cluster)
            deleted("a$cluster ", "$cluster ")
        }
    }

    @Test fun revertWindowRetainsAnExpectedSelectionAndIsOneShot() {
        val window = RevertWindow()
        val edit = RevertEdit(4, ". ", PreviousEdit.Text(" "))
        window.remember(edit)
        window.selectionChanged(EditorSelection(6, 6))
        assertTrue(edit.matches(EditorSelection(6, 6), "word. "))
        assertEquals(edit, window.take())
        assertNull(window.take())
    }

    @Test fun revertRejectsACursorMoveSelectionOrDifferentText() {
        val window = RevertWindow()
        val edit = RevertEdit(4, "明", PreviousEdit.Code("ab"))
        assertFalse(edit.matches(EditorSelection(5, 5), "text日"))
        assertFalse(edit.matches(EditorSelection(4, 5), "text明"))
        window.remember(edit)
        window.selectionChanged(EditorSelection(4, 4))
        window.selectionChanged(EditorSelection(5, 5))
        assertNull(window.take())
        window.remember(edit)
        window.clear()
        assertNull(window.take())
    }

    @Test fun trackpadUsesDensityScaledStepsAndCanReverseMidGesture() {
        val drag = CursorDrag(2 * CURSOR_STEP_DP)
        assertEquals(0, drag.feed(15f))
        assertEquals(1, drag.feed(11f))
        assertEquals(-2, drag.feed(-49f))
        assertEquals(0, drag.feed(10f))
        drag.reset()
        assertEquals(0, drag.feed(15f))
        assertEquals(1, drag.feed(7f))
    }

    private fun deleted(before: String, expected: String) {
        assertEquals(before, expected, before.takeLast(previousWordLength(before)))
    }
}
