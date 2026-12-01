package dev.munia.android

internal data class EditorSelection(val start: Int, val end: Int)

internal data class CompositionRange(val start: Int, val end: Int) {
    fun contains(selection: EditorSelection) =
        selection.start in start..end && selection.end in start..end
}

internal enum class EditorWrite { REJECTED, SUBMITTED, CONFIRMED }

internal interface CompositionTarget {
    fun selection(): EditorSelection?
    /** Null means the connection is current but cannot reliably report the span. */
    fun matches(range: CompositionRange, display: String, selection: EditorSelection? = null): Boolean?
    fun hasComposingSpan(range: CompositionRange, display: String): Boolean
    fun apply(result: EngineResult, anchor: Int?, verifyCommit: Boolean = true): EditorWrite
    fun replace(range: CompositionRange, result: EngineResult): Boolean
    fun finish()
}

internal class CompositionSession(
    private val engine: InputEngine,
    private val target: CompositionTarget,
    private val candidateCommitted: (Candidate) -> Unit = {},
    private val phrases: (() -> AssociatedPhrases)? = null,
    private val rankPhrases: (List<Candidate>) -> List<Candidate> = { it },
    private val phraseCommitted: (Candidate) -> Unit = {},
    private val revert: RevertWindow = RevertWindow(),
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val changed: () -> Unit = {},
) {
    var composition = Composition()
        private set
    var revision = 0L
        private set
    var expanded = false
        private set
    private var range: CompositionRange? = null
    private var closed = false
    private data class SelectionUpdate(
        val selection: EditorSelection, val range: CompositionRange?, val afterUndo: Boolean = false,
    )
    private var replacedUpdate: SelectionUpdate? = null
    private data class Confirmation(
        val edit: RevertEdit, val range: CompositionRange?, val submittedAt: Long, val accept: () -> Unit,
    )
    private var unconfirmed: Confirmation? = null
    private data class FollowUps(val context: String, val span: CompositionRange, val text: String,
                                 val candidates: List<Candidate>)
    private var offered: FollowUps? = null
    val followUps get() = offered?.candidates.orEmpty()
    val displayedCandidates get() = if (composition.raw.isNotEmpty()) composition.candidates else followUps

    fun hasValidSpan() =
        !closed && range?.let { target.matches(it, composition.display) } == true

    fun dismissFollowUps() {
        if (offered == null) return
        offered = null
        revision++
        changed()
    }

    fun endEditSequence() {
        unconfirmed = null
        replacedUpdate = null
        dismissFollowUps()
    }

    fun insert(text: String) = apply(EngineKey.Insert(text))
    fun backspace() = consume(EngineKey.Backspace)
    fun clear() = consume(EngineKey.Clear)
    fun space() = consume(EngineKey.Literal(" "))
    fun enter() = consume(EngineKey.Literal())
    fun literal(trailing: String = "") = consume(EngineKey.Literal(trailing))
    /** null means the original action still belongs to the editor. */
    fun boundary(trailing: String, verifyCommit: Boolean = true) =
        apply(EngineKey.Boundary(trailing), composingOnly = true, verifyCommit = verifyCommit)

    fun select(revision: Long, candidateId: String) {
        if (closed || revision != this.revision) return
        val followUp = offered
        if (followUp != null) selectPhrase(followUp, candidateId)
        else consume(EngineKey.Select(candidateId))
    }

    fun selectLiteral(revision: Long) {
        if (revision == this.revision) literal()
    }

    fun toggleExpanded(revision: Long) {
        if (closed || revision != this.revision || composition.candidates.isEmpty()) return
        expanded = !expanded
        changed()
    }

    fun selectionChanged(selection: EditorSelection, reportedRange: CompositionRange?) {
        if (offered == null && unconfirmed == null && range == null) return
        val current = target.selection()
        val active = range
        replacedUpdate?.let {
            if (reportedRange == active && active?.contains(selection) == true ||
                current != null && current != it.selection
            ) replacedUpdate = null
        }
        if (current != null && unconfirmed?.edit?.selection != current) unconfirmed = null
        // Selection updates can be queued behind a newer write.
        if (current != null && current != selection) return
        offered?.let { if (current != null && !stillAt(it)) dismissFollowUps() }
        confirmSubmitted(selection, reportedRange)
        if (active == null) return
        val superseded = replacedUpdate
        replacedUpdate = null
        if (reportedRange == active && active.contains(selection)) return
        if (superseded != null && superseded.selection == selection && superseded.range == reportedRange) {
            val stillComposing = if (superseded.afterUndo || reportedRange == null) {
                target.hasComposingSpan(active, composition.display)
            } else target.matches(active, composition.display) != false
            if (stillComposing) return
        }
        if (reportedRange == active || !active.contains(selection)) target.finish()
        publish(Composition(), null)
    }

    private fun confirmSubmitted(selection: EditorSelection, reportedRange: CompositionRange?) {
        val confirmation = unconfirmed ?: return
        if (selection != confirmation.edit.selection || nowMillis() - confirmation.submittedAt >= 1_000) {
            unconfirmed = null
            return
        }
        if (reportedRange != confirmation.range) return
        val matches = target.matches(confirmation.edit.range, confirmation.edit.committed, selection) ?: return
        unconfirmed = null
        if (!matches) return
        confirmation.accept()
        if (offered != null) {
            revision++
            changed()
        }
    }

    fun restore(edit: RevertEdit, raw: String): Boolean {
        if (closed || target.matches(edit.range, edit.committed, edit.selection) != true) return false
        val result = engine.handle(Composition(), EngineKey.Insert(raw))
        if (result.commit != null || result.composition.raw != raw || !target.replace(edit.range, result)) return false
        val superseded = SelectionUpdate(edit.selection, range, afterUndo = true)
        val restored = CompositionRange(edit.start, edit.start + result.composition.display.length)
        publish(result.composition, restored)
        if (edit.selection == EditorSelection(restored.end, restored.end)) replacedUpdate = superseded
        return true
    }

    fun close(finish: Boolean) {
        if (closed) return
        closed = true
        unconfirmed = null
        revert.clear()
        if (finish) {
            range?.let { if (target.matches(it, composition.display) != false) target.finish() }
        }
        if (range != null || offered != null) {
            offered = null
            publish(Composition(), null)
        }
    }

    private fun consume(key: EngineKey) = apply(key, composingOnly = true) != null

    private fun apply(key: EngineKey, composingOnly: Boolean = false, verifyCommit: Boolean = true): EditorWrite? {
        if (closed) return EditorWrite.REJECTED
        endEditSequence()
        var active = range
        if (active != null && target.matches(active, composition.display) == false) {
            // The last composing write belonged to this connection. Finalize its visible text
            // before another key can replace that marked span at the old cursor.
            target.finish()
            publish(Composition(), null)
            active = null
        }
        if (active == null && composingOnly) return null
        revert.clear()
        val result = engine.handle(composition, key)
        if (result.composition == composition && result.commit == null) return EditorWrite.SUBMITTED

        val anchor = active?.start ?: target.selection()?.let { minOf(it.start, it.end) }
        if (anchor == null && result.composition.raw.isNotEmpty()) {
            // Some editors omit absolute cursor positions. They still receive direct literal input.
            return target.apply(EngineResult(Composition(), EngineCommit(result.composition.raw)), anchor)
        }
        val write = target.apply(result, anchor, verifyCommit)
        if (write == EditorWrite.REJECTED) {
            if (active != null) target.finish()
            publish(Composition(), null)
            return write
        }
        val commit = result.commit
        val nextRange = if (anchor != null && result.composition.raw.isNotEmpty()) {
            val start = anchor + (result.commit?.text?.length ?: 0)
            CompositionRange(start, start + result.composition.display.length)
        } else null
        val candidate = (key as? EngineKey.Select)?.let { selected ->
            composition.candidates.firstOrNull { it.id == selected.id && it.id == commit?.candidateId }
        }
        if (candidate != null && commit != null && anchor != null) {
            val edit = RevertEdit(anchor, commit.text + result.composition.display, PreviousEdit.Code(composition.raw))
            finishWrite(write, Confirmation(edit, nextRange, nowMillis()) {
                candidateCommitted(candidate)
                revert.remember(edit)
                if (nextRange == null) offer("", commit.text, anchor)
            }, result.composition)
        } else publish(result.composition, nextRange)
        return write
    }

    private fun selectPhrase(offer: FollowUps, id: String) {
        val candidate = offer.candidates.firstOrNull { it.id == id } ?: return
        val result = EngineResult(Composition(), EngineCommit(candidate.commitText))
        val write = if (stillAt(offer)) target.apply(result, offer.span.end) else EditorWrite.REJECTED
        if (write == EditorWrite.REJECTED) {
            dismissFollowUps()
            return
        }
        offered = null
        revert.clear()
        val edit = RevertEdit(offer.span.end, candidate.commitText, PreviousEdit.Text(""))
        finishWrite(write, Confirmation(edit, null, nowMillis()) {
            phraseCommitted(candidate)
            revert.remember(edit)
            offer(offer.context, candidate.commitText, offer.span.end)
        }, result.composition)
    }

    private fun finishWrite(write: EditorWrite, confirmation: Confirmation, next: Composition) {
        val previous = range
        if (write == EditorWrite.CONFIRMED) confirmation.accept()
        publish(next, confirmation.range)
        if (write == EditorWrite.SUBMITTED) unconfirmed = confirmation
        if (previous != null && confirmation.range != null && previous.end == confirmation.range.end) {
            replacedUpdate = SelectionUpdate(confirmation.edit.selection, previous)
        }
    }

    private fun stillAt(offer: FollowUps) =
        target.matches(offer.span, offer.text, EditorSelection(offer.span.end, offer.span.end)) == true

    private fun offer(previous: String, text: String, start: Int) {
        val index = phrases?.invoke() ?: return
        val context = index.context(previous, text)
        val candidates = rankPhrases(index.after(context))
        if (candidates.isNotEmpty()) offered = FollowUps(
            context, CompositionRange(start, start + text.length), text, candidates,
        )
    }

    private fun publish(next: Composition, nextRange: CompositionRange?) {
        composition = next
        range = nextRange
        replacedUpdate = null
        unconfirmed = null
        revision++
        expanded = false
        changed()
    }
}
