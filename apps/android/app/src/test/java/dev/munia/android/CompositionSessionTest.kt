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
        assertEquals("", editor.committed)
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

    private class Target : CompositionTarget {
        var cursor: EditorSelection? = EditorSelection(0, 0)
        var composing = ""
        var committed = ""
        var writes = 0
        var finishes = 0
        private var anchor = 0

        override fun selection() = cursor

        override fun matches(range: CompositionRange, display: String) =
            cursor?.let(range::contains) == true && composing == display

        override fun apply(result: EngineResult): Boolean {
            writes++
            if (composing.isEmpty()) anchor = cursor?.start ?: 0
            result.commit?.let {
                committed += it.text
                anchor += it.text.length
            }
            composing = result.composition.display
            val end = anchor + composing.length
            cursor = EditorSelection(end, end)
            return true
        }

        override fun finish() {
            finishes++
            committed += composing
            composing = ""
        }
    }
}
