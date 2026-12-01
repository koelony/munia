package dev.munia.android

import android.content.Context
import android.text.Editable
import android.text.InputType
import android.text.Selection
import android.text.SpannableStringBuilder
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.SurroundingText
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class EditorConnectionTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun extractionFallbackOffsetsValidSelectionsAndRejectsPartialOrInvalidData() {
        val target = WindowedConnection(context, "abcd")
        target.understandsSurrounding = false
        val extracted = ExtractedText().apply {
            text = "abcd"
            startOffset = 12
            partialStartOffset = -1
            selectionStart = 2
            selectionEnd = 2
        }
        target.extraction = extracted
        val snapshot = target.editorSnapshot(before = 1, after = 1)!!
        assertEquals(EditorSelection(14, 14), snapshot.selection)
        assertEquals(13, snapshot.offset)
        assertEquals("bc", snapshot.text)
        extracted.selectionEnd = 5
        assertNull(target.editorSnapshot())
        extracted.selectionEnd = 2
        extracted.partialStartOffset = 0
        assertNull(target.editorSnapshot())
    }

    @Test fun unknownSelectionUsesPlatformDeleteForBothGestures() {
        val target = WindowedConnection(context, "before选after")
        Selection.setSelection(target.buffer, 6, 7)
        target.understandsSurrounding = false
        val events = mutableListOf<Int>()
        val typing = TypingInput(editor(), { target }, { events += it }, {})
        typing.delete()
        typing.deleteWord()
        assertEquals(listOf(KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_DEL), events)
        assertTrue(target.deletions.isEmpty())
        assertEquals("before选after", target.buffer.toString())
    }

    @Test fun aSnapshotSelectionIsDeletedEvenIfGetSelectedTextReturnsNull() {
        val target = WindowedConnection(context, "before选after")
        Selection.setSelection(target.buffer, 6, 7)
        val events = mutableListOf<Int>()
        TypingInput(editor(), { target }, { events += it }, {}).deleteWord()
        assertTrue(events.isEmpty())
        assertTrue(target.deletions.isEmpty())
        assertEquals("beforeafter", target.buffer.toString())
    }

    @Test fun anOddRegionalIndicatorRunExpandsTheWindowBeforeDeletingOnlyItsLastIndicator() {
        val target = WindowedConnection(context, "🇦".repeat(65))
        assertTrue(target.deletePreviousGrapheme())
        assertEquals(listOf(128, 1024), target.lookBehind)
        assertEquals(listOf(2), target.deletions)
        assertEquals("🇦".repeat(64), target.buffer.toString())
    }

    @Test fun aStillTruncatedRegionalIndicatorRunUsesPlatformDelete() {
        val target = WindowedConnection(context, "🇦".repeat(2100))
        val events = mutableListOf<Int>()
        TypingInput(editor(), { target }, { events += it }, {}).delete()
        assertEquals(listOf(128, 1024, 4096), target.lookBehind)
        assertEquals(listOf(KeyEvent.KEYCODE_DEL), events)
        assertTrue(target.deletions.isEmpty())
    }

    private fun editor() = KeyboardEditor.from(InputType.TYPE_CLASS_TEXT, 0)

    private class WindowedConnection(context: Context, initial: String) : BaseInputConnection(View(context), true) {
        val buffer = SpannableStringBuilder(initial).also { Selection.setSelection(it, it.length) }
        var understandsSurrounding = true
        var extraction: ExtractedText? = null
        val deletions = mutableListOf<Int>()
        val lookBehind = mutableListOf<Int>()

        override fun getEditable(): Editable = buffer
        override fun getSelectedText(flags: Int): CharSequence? = null
        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int) = extraction

        override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int): SurroundingText {
            lookBehind += beforeLength
            val start = Selection.getSelectionStart(buffer)
            val end = Selection.getSelectionEnd(buffer)
            val left = (minOf(start, end) - beforeLength).coerceAtLeast(0)
            val right = (maxOf(start, end) + afterLength).coerceAtMost(buffer.length)
            if (!understandsSurrounding) {
                return SurroundingText(buffer.subSequence(left, right), start - left, start - left, -1)
            }
            return SurroundingText(buffer.subSequence(left, right), start - left, end - left, left)
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            deletions += beforeLength
            return super.deleteSurroundingText(beforeLength, afterLength)
        }
    }
}
