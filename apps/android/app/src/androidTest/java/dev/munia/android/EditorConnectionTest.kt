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

    @Test fun selectionTextCanBeDeletedWithoutASelectionSnapshot() {
        for (word in listOf(false, true)) {
            val target = WindowedConnection(context, "before选after")
            target.understandsSurrounding = false
            target.exposesSelectedText = true
            Selection.setSelection(target.buffer, 6, 7)
            val events = mutableListOf<Int>()
            val typing = TypingInput(editor(), { target }, { events += it }, {})
            if (word) typing.deleteWord() else typing.delete()
            assertTrue(events.isEmpty())
            assertTrue(target.deletions.isEmpty())
            assertEquals("beforeafter", target.buffer.toString())
        }
    }

    @Test fun aTruncatedWordFallsBackToOneGraphemeAtAKnownCaret() {
        val preceding = "a".repeat(5000)
        val target = WindowedConnection(context, preceding + "e\u0301")
        val events = mutableListOf<Int>()
        TypingInput(editor(), { target }, { events += it }, {}).deleteWord()
        assertEquals(listOf(128, 1024, 4096), target.lookBehind)
        assertEquals(listOf(2), target.deletions)
        assertTrue(events.isEmpty())
        assertEquals(preceding, target.buffer.toString())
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

    @Test fun aCombiningMarkDoesNotHideATruncatedRegionalRun() {
        val target = WindowedConnection(context, "🇭🇰".repeat(33) + "\u0301")
        assertTrue(target.deletePreviousGrapheme())
        assertEquals(listOf(128, 1024), target.lookBehind)
        assertEquals(listOf(5), target.deletions)
        assertEquals("🇭🇰".repeat(32), target.buffer.toString())
    }

    @Test fun voiceWordDeletionKeepsItsBoundariesAndDeletesWholeEmoji() {
        val target = WindowedConnection(context, "say 👩🏽‍💻 ")
        assertTrue(target.deletePreviousVoiceWord())
        assertEquals("say ", target.buffer.toString())
    }

    @Test fun eachVoiceRepeatStopsAt64Utf16Units() {
        val target = WindowedConnection(context, "字".repeat(200))
        assertTrue(target.deletePreviousVoiceWord())
        assertEquals(listOf(64), target.deletions)
        assertEquals("字".repeat(136), target.buffer.toString())
    }

    @Test fun theVoiceRepeatCapNeverSplitsAGrapheme() {
        val prefix = "字".repeat(136) + "𠮷"
        val target = WindowedConnection(context, prefix + "字".repeat(63))
        assertTrue(target.deletePreviousVoiceWord())
        assertEquals(listOf(63), target.deletions)
        assertEquals(prefix, target.buffer.toString())
    }

    @Test fun voiceWordDeletionUsesValidatedRelativeBoundsAndTreatsTheLeftEdgeAsClipped() {
        val target = WindowedConnection(context, "say hello").apply { understandsSurrounding = false }
        assertTrue(target.deletePreviousVoiceWord())
        assertEquals("say ", target.buffer.toString())
        assertEquals(listOf(5), target.deletions)

        val clipped = WindowedConnection(context, "hello").apply { understandsSurrounding = false }
        assertTrue(clipped.deletePreviousVoiceWord())
        assertEquals("hell", clipped.buffer.toString())
        assertEquals(listOf(128, 1024, 4096), clipped.lookBehind)
    }

    @Test fun voiceWordDeletionReplacesAValidatedRelativeSelection() {
        val target = WindowedConnection(context, "say hello").apply { understandsSurrounding = false }
        Selection.setSelection(target.buffer, 4, 9)
        assertTrue(target.deletePreviousVoiceWord())
        assertEquals("say ", target.buffer.toString())
        assertTrue(target.deletions.isEmpty())
    }

    @Test fun ineligibleEmojiInsertionSkipsRecentsReadBack() {
        val target = WindowedConnection(context, "")
        val typing = TypingInput(editor(), { target }, {}, {})
        val recent = mutableListOf<String>()
        typing.insertEmoji("😃", recentsEligible = false, remember = { recent += it })
        assertEquals("😃", target.buffer.toString())
        assertTrue(target.lookBehind.isEmpty())
        assertTrue(recent.isEmpty())
        typing.insertEmoji("😉", recentsEligible = true, remember = { recent += it })
        assertEquals(listOf(0, 2), target.lookBehind)
        assertEquals(listOf("😉"), recent)
    }

    @Test fun privateEmojiCompletesACompositionWithoutReadingBackTheCommit() {
        val target = WindowedConnection(context, "")
        val typing = TypingInput(editor(), { target }, {}, {})
        val engine = ShapeEngine(listOf(LexiconEntry("日", "a", 1)), ChineseLayout.CANGJIE)
        typing.composition = CompositionSession(engine, AndroidCompositionTarget(target) { target })
        typing.code("a", letter = true)
        target.lookBehind.clear()
        typing.insertEmoji("😃", recentsEligible = false, remember = { error("Unexpected recent emoji") })
        assertEquals("日😃", target.buffer.toString())
        assertEquals(listOf(1), target.lookBehind) // Span validation before the commit.
    }

    @Test fun aSubmittedPrefixKeepsTheSuffixComposingWithoutReadBack() {
        val target = WindowedConnection(context, "")
        val undo = RevertWindow()
        val learned = mutableListOf<String>()
        val prefix = Candidate("first", "甲", 1, "Test")
        val engine = InputEngine { composition, key ->
            editCode(composition, key) { raw ->
                Composition(raw, candidates = listOf(prefix).filter { raw.startsWith("a") })
            }
        }
        val session = CompositionSession(engine, AndroidCompositionTarget(target) { target },
            candidateCommitted = { learned += it.id }, revert = undo)
        session.insert("ab")
        target.hideReadBackAfterCommit = true
        session.select(session.revision, "first")
        assertEquals("b", session.composition.raw)
        assertEquals("甲b", target.buffer.toString())
        assertTrue(learned.isEmpty())
        assertNull(undo.pending)
        assertEquals(0, target.finishes)

        // The earlier full span can arrive at the same caret while read-back is unavailable.
        session.selectionChanged(EditorSelection(2, 2), CompositionRange(0, 2))
        assertEquals("b", session.composition.raw)
        // Keep the suffix editable even if the next key arrives before read-back recovers.
        session.insert("c")
        assertEquals("bc", session.composition.raw)
        assertEquals("甲bc", target.buffer.toString())
        assertEquals(0, target.finishes)
        target.understandsSurrounding = true
        session.selectionChanged(EditorSelection(3, 3), CompositionRange(1, 3))
        assertTrue(learned.isEmpty())
        assertNull(undo.pending)
    }

    @Test fun aSubmittedCommitCanBeConfirmedLaterByAnEditorCallbackAndReadBack() {
        val target = WindowedConnection(context, "")
        val learned = mutableListOf<String>()
        val undo = RevertWindow()
        val engine = ShapeEngine(listOf(LexiconEntry("明", "ab", 1)), ChineseLayout.CANGJIE)
        val session = CompositionSession(engine, AndroidCompositionTarget(target) { target },
            candidateCommitted = { learned += it.id }, revert = undo)
        session.insert("ab")
        val candidate = session.composition.candidates.first()
        target.hideReadBackAfterCommit = true
        session.select(session.revision, candidate.id)
        assertTrue(learned.isEmpty())
        assertNull(undo.pending)
        target.understandsSurrounding = true
        session.selectionChanged(EditorSelection(1, 1), null)
        assertEquals(listOf(candidate.id), learned)
        assertNotNull(undo.pending)
    }

    @Test fun anIgnoredSameTextCommitDoesNotLearnOrArmUndo() {
        val target = WindowedConnection(context, "")
        val learned = mutableListOf<String>()
        val undo = RevertWindow()
        val engine = ShapeEngine(listOf(LexiconEntry("日", "a", 1)), ChineseLayout.CANGJIE)
        val session = CompositionSession(engine, AndroidCompositionTarget(target) { target },
            candidateCommitted = { learned += it.id }, revert = undo)
        session.insert("a")
        session.selectionChanged(EditorSelection(1, 1), CompositionRange(0, 1))
        val candidate = session.composition.candidates.first()
        target.ignoreCommit = true
        session.select(session.revision, candidate.id)
        assertEquals("日", target.buffer.toString())
        assertEquals(0, BaseInputConnection.getComposingSpanStart(target.buffer))
        session.selectionChanged(EditorSelection(1, 1), CompositionRange(0, 1))
        assertTrue(learned.isEmpty())
        assertNull(undo.pending)
    }

    @Test fun aRestoredSpanCanBeDistinguishedFromIdenticalCommittedText() {
        val target = WindowedConnection(context, "")
        val adapter = AndroidCompositionTarget(target) { target }
        val range = CompositionRange(0, 1)
        val result = EngineResult(Composition("a", "日"))
        target.commitText("日", 1)
        assertTrue(adapter.replace(range, result))
        assertTrue(adapter.hasComposingSpan(range, "日"))
        target.finishComposingText()
        assertEquals("日", target.buffer.toString())
        assertEquals(true, adapter.matches(range, "日"))
        assertFalse(adapter.hasComposingSpan(range, "日"))
    }

    @Test fun aSurfaceRestartCanOnlyRetainASpanInTheBoundEditor() {
        val bound = WindowedConnection(context, "")
        val other = WindowedConnection(context, "日")
        var current = bound
        val engine = ShapeEngine(listOf(LexiconEntry("日", "a", 1)), ChineseLayout.CANGJIE)
        val session = CompositionSession(engine, AndroidCompositionTarget(bound) { current })
        session.insert("a")
        assertTrue(session.hasValidSpan())
        Selection.setSelection(bound.buffer, 0, 0)
        assertTrue(session.hasValidSpan())
        current = other
        assertFalse(session.hasValidSpan())
    }

    private fun editor() = KeyboardEditor.from(InputType.TYPE_CLASS_TEXT, 0)

    private class WindowedConnection(context: Context, initial: String) : BaseInputConnection(View(context), true) {
        val buffer = SpannableStringBuilder(initial).also { Selection.setSelection(it, it.length) }
        var understandsSurrounding = true
        var exposesSelectedText = false
        var hideReadBackAfterCommit = false
        var ignoreCommit = false
        var finishes = 0
        var extraction: ExtractedText? = null
        val deletions = mutableListOf<Int>()
        val lookBehind = mutableListOf<Int>()

        override fun getEditable(): Editable = buffer
        override fun getSelectedText(flags: Int): CharSequence? =
            if (exposesSelectedText) super.getSelectedText(flags) else null
        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int) = extraction

        override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int): SurroundingText {
            lookBehind += beforeLength
            val start = Selection.getSelectionStart(buffer)
            val end = Selection.getSelectionEnd(buffer)
            val left = (minOf(start, end) - beforeLength).coerceAtLeast(0)
            val right = (maxOf(start, end) + afterLength).coerceAtMost(buffer.length)
            val offset = if (understandsSurrounding) left else -1
            return SurroundingText(buffer.subSequence(left, right), start - left, end - left, offset)
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            deletions += beforeLength
            return super.deleteSurroundingText(beforeLength, afterLength)
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            if (ignoreCommit) return true
            val result = super.commitText(text, newCursorPosition)
            if (hideReadBackAfterCommit) understandsSurrounding = false
            return result
        }

        override fun finishComposingText(): Boolean {
            finishes++
            return super.finishComposingText()
        }
    }
}
