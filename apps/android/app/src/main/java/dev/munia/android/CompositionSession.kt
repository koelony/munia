package dev.munia.android

internal data class EditorSelection(val start: Int, val end: Int)

internal data class CompositionRange(val start: Int, val end: Int) {
    fun contains(selection: EditorSelection) =
        selection.start in start..end && selection.end in start..end
}

internal interface CompositionTarget {
    fun selection(): EditorSelection?
    fun matches(range: CompositionRange, display: String): Boolean
    fun apply(result: EngineResult, anchor: Int?): Boolean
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
    private data class SelectionUpdate(val selection: EditorSelection, val range: CompositionRange?)
    private var replacedUpdate: SelectionUpdate? = null
    private data class FollowUps(val context: String, val span: CompositionRange, val text: String,
                                 val candidates: List<Candidate>)
    private var offered: FollowUps? = null
    val followUps get() = offered?.candidates.orEmpty()
    val displayedCandidates get() = if (composition.raw.isNotEmpty()) composition.candidates else followUps

    fun dismissFollowUps() {
        if (offered == null) return
        offered = null
        revision++
        changed()
    }

    fun insert(text: String) = apply(EngineKey.Insert(text))
    fun backspace() = consume(EngineKey.Backspace)
    fun clear() = consume(EngineKey.Clear)
    fun space() = consume(EngineKey.Literal(" "))
    fun enter() = consume(EngineKey.Literal())
    fun literal(trailing: String = "") = consume(EngineKey.Literal(trailing))
    /** null means the original action still belongs to the editor. */
    fun boundary(trailing: String): Boolean? = apply(EngineKey.Boundary(trailing), composingOnly = true)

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
        offered?.let { if (target.selection() == selection && !stillAt(it)) dismissFollowUps() }
        val active = range ?: return
        // Selection updates can be queued behind a newer write.
        if (target.selection() != selection) return
        if (reportedRange == active && active.contains(selection)) return
        if (replacedUpdate == SelectionUpdate(selection, reportedRange) && target.matches(active, composition.display)) return
        if (reportedRange == active || !active.contains(selection)) target.finish()
        publish(Composition(), null)
    }

    fun restore(edit: RevertEdit, raw: String): Boolean {
        if (closed || target.selection() != edit.selection || !target.matches(edit.range, edit.committed)) return false
        val result = engine.handle(Composition(), EngineKey.Insert(raw))
        if (result.commit != null || result.composition.raw != raw || !target.replace(edit.range, result)) return false
        val superseded = SelectionUpdate(edit.selection, range)
        publish(result.composition, CompositionRange(edit.start, edit.start + result.composition.display.length))
        replacedUpdate = superseded
        return true
    }

    fun close(finish: Boolean) {
        if (closed) return
        closed = true
        revert.clear()
        if (finish) {
            range?.let { if (target.matches(it, composition.display)) target.finish() }
        }
        if (range != null || offered != null) {
            offered = null
            publish(Composition(), null)
        }
    }

    private fun consume(key: EngineKey) = apply(key, composingOnly = true) != null

    private fun apply(key: EngineKey, composingOnly: Boolean = false): Boolean? {
        if (closed) return false
        dismissFollowUps()
        var active = range
        if (active != null && !target.matches(active, composition.display)) {
            // The last composing write belonged to this connection. Finalize its visible text
            // before another key can replace that marked span at the old cursor.
            target.finish()
            publish(Composition(), null)
            active = null
        }
        if (active == null && composingOnly) return null
        revert.clear()
        val result = engine.handle(composition, key)
        if (result.composition == composition && result.commit == null) return true

        val anchor = active?.start ?: target.selection()?.let { minOf(it.start, it.end) }
        if (anchor == null && result.composition.raw.isNotEmpty()) {
            // Some editors omit absolute cursor positions. They still receive direct literal input.
            return target.apply(EngineResult(Composition(), EngineCommit(result.composition.raw)), anchor)
        }
        if (!target.apply(result, anchor)) {
            if (active != null) target.finish()
            publish(Composition(), null)
            return false
        }
        val commit = result.commit
        if (key is EngineKey.Select && commit != null && commit.candidateId == key.id && anchor != null) {
            composition.candidates.firstOrNull { it.id == key.id }?.let(candidateCommitted)
            revert.remember(RevertEdit(
                anchor, commit.text + result.composition.display, PreviousEdit.Code(composition.raw),
            ))
            if (result.composition.raw.isEmpty()) offer("", commit.text, anchor)
        }
        val nextRange = if (anchor != null && result.composition.raw.isNotEmpty()) {
            val start = anchor + (result.commit?.text?.length ?: 0)
            CompositionRange(start, start + result.composition.display.length)
        } else null
        publish(result.composition, nextRange)
        return true
    }

    private fun selectPhrase(offer: FollowUps, id: String) {
        val candidate = offer.candidates.firstOrNull { it.id == id } ?: return
        if (!stillAt(offer) ||
            !target.apply(EngineResult(Composition(), EngineCommit(candidate.commitText)), offer.span.end)
        ) {
            dismissFollowUps()
            return
        }
        phraseCommitted(candidate)
        revert.remember(RevertEdit(offer.span.end, candidate.commitText, PreviousEdit.Text("")))
        offered = null
        offer(offer.context, candidate.commitText, offer.span.end)
        publish(Composition(), null)
    }

    private fun stillAt(offer: FollowUps) =
        target.selection() == EditorSelection(offer.span.end, offer.span.end) &&
            target.matches(offer.span, offer.text)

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
        revision++
        expanded = false
        changed()
    }
}
