package dev.munia.android

internal data class EditorSelection(val start: Int, val end: Int)

internal data class CompositionRange(val start: Int, val end: Int) {
    fun contains(selection: EditorSelection) =
        selection.start in start..end && selection.end in start..end
}

internal interface CompositionTarget {
    fun selection(): EditorSelection?
    fun matches(range: CompositionRange, display: String): Boolean
    fun apply(result: EngineResult): Boolean
    fun finish()
}

internal class CompositionSession(
    private val engine: InputEngine,
    private val target: CompositionTarget,
    private val candidateCommitted: (Candidate) -> Unit = {},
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

    fun insert(text: String) = apply(EngineKey.Insert(text))
    fun backspace() = consume(EngineKey.Backspace)
    fun space() = consume(EngineKey.Literal(" "))
    fun enter() = consume(EngineKey.Literal())
    fun literal(trailing: String = "") = consume(EngineKey.Literal(trailing))
    fun boundary(trailing: String) = consume(EngineKey.Boundary(trailing))

    fun select(revision: Long, candidateId: String) {
        if (revision == this.revision) consume(EngineKey.Select(candidateId))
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
        val active = range ?: return
        // Selection updates can be queued behind a newer write.
        if (target.selection() != selection) return
        if (reportedRange == active && active.contains(selection)) return
        if (reportedRange == active) target.finish()
        publish(Composition(), null)
    }

    fun close(finish: Boolean) {
        if (closed) return
        closed = true
        if (finish) {
            range?.let { if (target.matches(it, composition.display)) target.finish() }
        }
        if (range != null) publish(Composition(), null)
    }

    private fun consume(key: EngineKey): Boolean {
        if (closed) return true
        if (range == null) return false
        apply(key)
        return true
    }

    private fun apply(key: EngineKey) {
        if (closed) return
        val active = range
        if (active != null && !target.matches(active, composition.display)) {
            publish(Composition(), null)
            return
        }
        val result = engine.handle(composition, key)
        if (result.composition == composition && result.commit == null) return

        val anchor = active?.start ?: target.selection()?.let { minOf(it.start, it.end) }
        if (anchor == null && result.composition.raw.isNotEmpty()) {
            // Some editors omit absolute cursor positions. They still receive direct literal input.
            target.apply(EngineResult(Composition(), EngineCommit(result.composition.raw)))
            return
        }
        if (!target.apply(result)) {
            if (active != null && target.matches(active, composition.display)) target.finish()
            publish(Composition(), null)
            return
        }
        if (key is EngineKey.Select && result.commit?.candidateId == key.id) {
            // Explicit commits are also the integration point for future post-commit suggestions.
            composition.candidates.firstOrNull { it.id == key.id }?.let(candidateCommitted)
        }
        val nextRange = if (anchor != null && result.composition.raw.isNotEmpty()) {
            val start = anchor + (result.commit?.text?.length ?: 0)
            CompositionRange(start, start + result.composition.display.length)
        } else null
        publish(result.composition, nextRange)
    }

    private fun publish(next: Composition, nextRange: CompositionRange?) {
        composition = next
        range = nextRange
        revision++
        expanded = false
        changed()
    }
}
