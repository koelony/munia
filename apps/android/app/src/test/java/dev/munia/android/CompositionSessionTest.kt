package dev.munia.android

import org.junit.Assert.*
import org.junit.Test

internal object FakeEngine : InputEngine {
    override fun handle(composition: Composition, key: EngineKey) = editCode(composition, key) { raw ->
        val candidates = buildList {
            if (raw.startsWith("ab")) add(Candidate("word", "甲乙", 2, "Fake"))
            if (raw.startsWith("a")) add(Candidate("first", "甲", 1, "Fake"))
            if (raw.startsWith("b")) add(Candidate("second", "乙", 1, "Fake"))
        }
        Composition(raw, raw, candidates)
    }
}

class CompositionSessionTest {
    private val editor = Target()
    private val session = CompositionSession(FakeEngine, editor)

    @Test fun typesAndBackspacesInTheComposingSpan() {
        session.insert("a")
        session.insert("b")
        assertEquals("ab", editor.composing)
        assertEquals(listOf("甲乙", "甲"), session.composition.candidates.map { it.text })
        assertTrue(session.backspace())
        assertEquals("a", editor.composing)
        assertTrue(session.backspace())
        assertEquals("", editor.composing)
        assertFalse(session.backspace())
    }

    @Test fun candidateTapCanCommitAPrefixAndKeepASuffixComposing() {
        session.insert("ab")
        val revision = session.revision
        session.toggleExpanded(revision)
        assertTrue(session.expanded)
        session.select(revision, "first")
        assertEquals("甲", editor.committed)
        assertEquals("b", editor.composing)
        assertFalse(session.expanded)
        session.select(revision, "second")
        assertEquals("甲", editor.committed)
        session.select(session.revision, "second")
        assertEquals("甲乙", editor.committed)
        assertEquals("", editor.composing)
    }

    @Test fun spaceConfirmsTheRawLiteralAndInsertsOneSpace() {
        session.insert("ab")
        assertTrue(session.space())
        assertEquals("ab ", editor.committed)
        assertFalse(session.space())
    }

    @Test fun enterConsumesTheFirstPressAndLeavesTheSecondForTheEditor() {
        session.insert("Ab")
        assertTrue(session.enter())
        assertEquals("Ab", editor.committed)
        assertFalse(session.enter())
    }

    @Test fun literalButtonPreservesCaseAndSupportsFollowingPunctuation() {
        session.insert("AB")
        session.selectLiteral(session.revision)
        session.insert("ab")
        session.literal("。")
        assertEquals("ABab。", editor.committed)
    }

    @Test fun digitsAndPunctuationConfirmFirstFullCandidateOrPreserveRaw() {
        session.insert("ab")
        assertEquals(EditorWrite.CONFIRMED, session.boundary("。"))
        assertEquals("甲乙。", editor.committed)
        session.insert("ax")
        assertEquals(EditorWrite.CONFIRMED, session.boundary("5"))
        assertEquals("甲乙。ax5", editor.committed)
        assertNull(session.boundary("5"))
        session.insert("ab")
        assertTrue(session.space())
        assertEquals("甲乙。ax5ab ", editor.committed)
    }

    @Test fun onlySuccessfulExplicitSelectionsEmitTheLearningHook() {
        val selected = mutableListOf<String>()
        val session = CompositionSession(FakeEngine, editor, candidateCommitted = { selected.add(it.id) })
        session.insert("ab")
        session.boundary("。")
        session.insert("ab")
        session.select(session.revision - 1, "word")
        assertTrue(selected.isEmpty())
        session.select(session.revision, "word")
        assertEquals(listOf("word"), selected)
    }

    @Test fun fieldSwitchDropsStateAndIgnoresLateCandidateTaps() {
        session.insert("ab")
        val revision = session.revision
        session.close(finish = false)
        session.select(revision, "word")
        session.insert("a")
        assertEquals(1, editor.writes)
        assertEquals("", editor.committed)
        assertEquals("", session.composition.raw)
    }

    @Test fun finishInputRetainsDisplayedTextInPlace() {
        session.insert("ab")
        session.close(finish = true)
        assertEquals("ab", editor.committed)
        assertEquals(1, editor.writes)
        assertEquals(1, editor.finishes)
    }

    @Test fun cursorJumpEndsAnOwnedSpanWithoutReinsertingIt() {
        editor.cursor = EditorSelection(5, 5)
        session.insert("ab")
        val range = CompositionRange(5, 7)
        val inside = EditorSelection(6, 6)
        editor.cursor = inside
        session.selectionChanged(inside, range)
        assertEquals("ab", session.composition.raw)
        val outside = EditorSelection(1, 1)
        editor.cursor = outside
        session.selectionChanged(outside, range)
        assertEquals("", session.composition.raw)
        assertEquals("ab", editor.committed)
        assertEquals(1, editor.writes)
    }

    @Test fun supersededSelectionCallbacksAndChangedSpansCannotCommitStaleCandidates() {
        session.insert("ab")
        session.selectionChanged(EditorSelection(0, 0), null)
        assertEquals("ab", session.composition.raw)
        editor.composing = "changed"
        session.select(session.revision, "word")
        assertEquals("", session.composition.raw)
        assertEquals("changed", editor.committed)
        assertEquals(1, editor.writes)
    }

    @Test fun noopInputCommitsDirectlyAndUnanchoredCompositionFallsBackToLiteral() {
        val noop = CompositionSession(NoopEngine, editor)
        noop.insert("a")
        assertEquals("a", editor.committed)
        assertFalse(noop.backspace())
        editor.cursor = null
        session.insert("ab")
        assertEquals("aab", editor.committed)
        assertEquals("", session.composition.raw)
    }

    @Test fun followUpsChainAfterACommitAndCanBeLearnedSeparately() {
        val index = AssociatedPhrases(listOf(
            LexiconEntry("甲乙", "a1 b1", 3), LexiconEntry("甲乙丙", "a1 b1 c1", 2),
        ))
        val learned = mutableListOf<String>()
        val session = CompositionSession(FakeEngine, editor, phrases = { index }, phraseCommitted = { learned += it.id })
        session.insert("a")
        session.select(session.revision, "first")
        assertEquals(listOf("乙", "乙丙"), session.followUps.map { it.text })
        session.select(session.revision, "甲乙")
        assertEquals(listOf("丙"), session.followUps.map { it.text })
        session.select(session.revision, "甲乙丙")
        assertEquals("甲乙丙", editor.committed)
        assertEquals(listOf("甲乙", "甲乙丙"), learned)
        assertTrue(session.followUps.isEmpty())
    }

    @Test fun anyKeyCursorJumpAndAFieldSwitchInvalidateFollowUps() {
        for (dismiss in listOf<(CompositionSession) -> Unit>(
            { it.insert("b") }, { it.backspace() }, { it.dismissFollowUps() },
            { editor.cursor = EditorSelection(0, 0); it.selectionChanged(editor.cursor!!, null) },
            { it.close(finish = false) },
        )) {
            val index = AssociatedPhrases(listOf(LexiconEntry("甲乙", "a1 b1", 3)))
            val session = CompositionSession(FakeEngine, editor, phrases = { index })
            session.insert("a")
            session.select(session.revision, "first")
            val revision = session.revision
            assertEquals(listOf("乙"), session.followUps.map { it.text })
            val writesBefore = editor.writes
            dismiss(session)
            assertTrue(session.followUps.isEmpty())
            val writesAfter = editor.writes
            assertTrue(writesAfter in writesBefore..writesBefore + 1)
            session.select(revision, "甲乙")
            assertEquals(writesAfter, editor.writes)
        }
    }

    @Test fun followUpTapChecksAnchorEvenBeforeTheCursorCallback() {
        val index = AssociatedPhrases(listOf(LexiconEntry("甲乙", "a1 b1", 3)))
        val session = CompositionSession(FakeEngine, editor, phrases = { index })
        session.insert("a")
        session.select(session.revision, "first")
        editor.cursor = EditorSelection(0, 0)
        session.select(session.revision, "甲乙")
        assertEquals("甲", editor.committed)
        assertTrue(session.followUps.isEmpty())
    }

    @Test fun wordDeleteClearsTheRawBufferBeforeTouchingConfirmedText() {
        editor.committed = "先前"
        editor.cursor = EditorSelection(2, 2)
        session.insert("ab")
        assertTrue(session.clear())
        assertTrue(session.composition.raw.isEmpty())
        assertEquals("先前", editor.committed)
        assertEquals("", editor.composing)
        assertFalse(session.clear())
    }

    @Test fun candidateRevertReopensTheWholeOriginalCodeIncludingAnUnconsumedSuffix() {
        val revert = RevertWindow()
        val session = CompositionSession(FakeEngine, editor, revert = revert)
        session.insert("ab")
        session.select(session.revision, "first")
        assertEquals("甲", editor.committed)
        assertEquals("b", editor.composing)
        val edit = revert.take()!!
        assertEquals(RevertEdit(0, "甲b", PreviousEdit.Code("ab")), edit)
        assertTrue(session.restore(edit, "ab"))
        assertEquals("", editor.committed)
        assertEquals("ab", editor.composing)
        assertEquals(listOf("甲乙", "甲"), session.composition.candidates.map { it.text })
        assertNull(revert.take())
    }

    @Test fun candidateRevertDoesNotWriteAfterTheAnchorChanges() {
        val revert = RevertWindow()
        val session = CompositionSession(FakeEngine, editor, revert = revert)
        session.insert("a")
        session.select(session.revision, "first")
        val edit = revert.take()!!
        editor.cursor = EditorSelection(0, 0)
        assertFalse(session.restore(edit, "a"))
        assertEquals("甲", editor.committed)
    }

    @Test fun nextLetterFinishesTheOldSpanBeforeTheCursorCallback() {
        val shape = ShapeEngine(listOf(LexiconEntry("日", "a", 1), LexiconEntry("月", "b", 1)), ChineseLayout.CANGJIE)
        val session = CompositionSession(shape, editor)
        editor.committed = "xyz"
        editor.cursor = EditorSelection(3, 3)
        session.insert("a")
        editor.cursor = EditorSelection(0, 0)
        session.insert("b")
        assertEquals("xyz日", editor.committed)
        assertEquals("b", session.composition.raw)
        assertEquals("月", editor.composing)
        assertEquals(EditorSelection(1, 1), editor.cursor)
    }

    @Test fun delayedCommitCallbackDoesNotClearTheRestoredSpanAtTheSameCursor() {
        val (session, edit) = restoreDayCandidate()
        session.selectionChanged(edit.selection, null)
        assertEquals("a", session.composition.raw)
        assertTrue(session.backspace())
        assertEquals("", editor.composing)
    }

    @Test fun theUndoExemptionOnlyCoversOneSupersededCallback() {
        val (session, edit) = restoreDayCandidate()
        session.selectionChanged(edit.selection, null)
        assertEquals("a", session.composition.raw)
        editor.finish()
        session.selectionChanged(edit.selection, null)
        assertEquals("", session.composition.raw)
        session.insert("b")
        assertEquals("日", editor.committed)
        assertEquals("月", editor.composing)
    }

    @Test fun acknowledgingTheRestoredSpanExpiresTheUndoExemption() {
        val (session, edit) = restoreDayCandidate()
        session.selectionChanged(edit.selection, edit.range)
        editor.finish()
        session.selectionChanged(edit.selection, null)
        assertEquals("", session.composition.raw)
        session.insert("b")
        assertEquals("日", editor.committed)
        assertEquals("月", editor.composing)
    }

    @Test fun aGenuineRangeLossBeforeUndoAcknowledgementIsNotExempt() {
        val (session, edit) = restoreDayCandidate()
        editor.finish()
        session.selectionChanged(edit.selection, null)
        assertEquals("", session.composition.raw)
        session.insert("b")
        assertEquals("日", editor.committed)
        assertEquals("月", editor.composing)
    }

    @Test fun aSubmittedCommitExpiresIfTheEditorNeverAcknowledgesItPromptly() {
        var time = 0L
        val learned = mutableListOf<String>()
        val undo = RevertWindow()
        val session = CompositionSession(FakeEngine, editor, candidateCommitted = { learned += it.id },
            revert = undo, nowMillis = { time })
        session.insert("a")
        editor.submitWithoutConfirmation = true
        session.select(session.revision, "first")
        assertEquals("甲", editor.committed)
        time = 1_000L
        session.selectionChanged(EditorSelection(1, 1), null)
        assertTrue(learned.isEmpty())
        assertNull(undo.pending)
    }

    @Test fun aNewEditReturningToTheOldCaretDoesNotRearmTheUndoExemption() {
        val (session, edit) = restoreDayCandidate()
        session.insert("b")
        assertTrue(session.backspace())
        assertEquals(edit.selection, editor.cursor)
        editor.finish()
        session.selectionChanged(edit.selection, null)
        assertEquals("", session.composition.raw)
    }

    @Test fun aReadBackCaretMoveExpiresTheExemptionBeforeCallbacksCatchUp() {
        val (session, edit) = restoreDayCandidate()
        editor.cursor = EditorSelection(0, 0)
        session.selectionChanged(edit.selection, null)
        assertEquals("a", session.composition.raw)
        editor.cursor = edit.selection
        editor.finish()
        session.selectionChanged(edit.selection, null)
        assertEquals("", session.composition.raw)
    }

    private fun restoreDayCandidate(): Pair<CompositionSession, RevertEdit> {
        val shape = ShapeEngine(listOf(LexiconEntry("日", "a", 1), LexiconEntry("月", "b", 1)), ChineseLayout.CANGJIE)
        val revert = RevertWindow()
        val session = CompositionSession(shape, editor, revert = revert)
        session.insert("a")
        session.select(session.revision, session.composition.candidates.first().id)
        val edit = revert.take()!!
        assertTrue(session.restore(edit, "a"))
        return session to edit
    }

    @Test fun aRejectedFollowUpDoesNotLearnChainOrOfferUndo() {
        val index = AssociatedPhrases(listOf(LexiconEntry("甲乙", "a1 b1", 3)))
        val learned = mutableListOf<String>()
        val undo = RevertWindow()
        val session = CompositionSession(FakeEngine, editor, phrases = { index }, revert = undo,
            phraseCommitted = { learned += it.id })
        session.insert("a")
        session.select(session.revision, "first")
        assertEquals(listOf("乙"), session.followUps.map { it.text })
        val originalUndo = undo.pending
        editor.rejectNextWrite = true
        session.select(session.revision, "甲乙")
        assertTrue(learned.isEmpty())
        assertTrue(session.followUps.isEmpty())
        assertEquals("甲", editor.committed)
        assertEquals(originalUndo, undo.pending)
    }

    @Test fun aRejectedCompositionBoundaryIsHandledAndReportsFailure() {
        session.insert("a")
        editor.rejectNextWrite = true
        assertEquals(EditorWrite.REJECTED, session.boundary("😉"))
        assertEquals("", session.composition.raw)
        assertEquals("a", editor.committed)
    }

    private class Target : CompositionTarget {
        var cursor: EditorSelection? = EditorSelection(0, 0)
        var composing = ""
        var committed = ""
        var writes = 0
        var rejectNextWrite = false
        var submitWithoutConfirmation = false
        var finishes = 0
        private var anchor = 0

        override fun selection() = cursor

        override fun matches(range: CompositionRange, display: String, selection: EditorSelection?) =
            (selection == null || cursor == selection) && cursor?.let(range::contains) == true &&
                (composing == display || (committed + composing).endsWith(display))

        override fun hasComposingSpan(range: CompositionRange, display: String) =
            composing == display && anchor == range.start && anchor + composing.length == range.end

        override fun apply(result: EngineResult, anchor: Int?, verifyCommit: Boolean): EditorWrite {
            writes++
            if (rejectNextWrite) {
                rejectNextWrite = false
                return EditorWrite.REJECTED
            }
            if (composing.isEmpty()) this.anchor = cursor?.start ?: 0
            result.commit?.let {
                committed += it.text
                this.anchor += it.text.length
            }
            composing = result.composition.display
            val end = this.anchor + composing.length
            cursor = EditorSelection(end, end)
            return if (verifyCommit && !submitWithoutConfirmation) EditorWrite.CONFIRMED else EditorWrite.SUBMITTED
        }

        override fun replace(range: CompositionRange, result: EngineResult): Boolean {
            committed = committed.take(range.start)
            composing = result.composition.display
            anchor = range.start
            cursor = EditorSelection(anchor + composing.length, anchor + composing.length)
            return true
        }

        override fun finish() {
            finishes++
            committed += composing
            composing = ""
        }
    }
}
