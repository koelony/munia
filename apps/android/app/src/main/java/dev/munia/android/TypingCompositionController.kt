package dev.munia.android

import android.content.Context
import android.view.View
import android.view.inputmethod.InputConnection
import android.widget.FrameLayout

/** Owns the editor-bound composition, its candidate surfaces and their offline dictionaries. */
internal class TypingCompositionController(
    private val app: MuniaApp,
    private val settings: TypingSettingsBridge,
) {
    private val dictionaries get() = app.typingDictionaries
    private val engines get() = app.typingEngines
    private val learning get() = settings.learning
    private val phrases by lazy { AssociatedPhrases(dictionaries.associatedEntries) }
    private val phraseScope by lazy { learningScope("associated", dictionaries.associatedEntries) }
    private val lookup = CandidateLookupView()
    private var session: CompositionSession? = null
    private var candidates: CandidateViews? = null
    private var hardwareCandidates: CandidateViews? = null

    val hasHardwareContent get() = session?.let {
        it.composition.raw.isNotEmpty() || it.followUps.isNotEmpty()
    } == true

    fun start(
        state: KeyboardState, input: TypingInput, currentConnection: () -> InputConnection?, changed: () -> Unit,
    ) {
        val editor = state.editor ?: return
        if (state.mode != KeyboardMode.CHINESE || !editor.canChooseManualLayout) return
        val bound = currentConnection() ?: return
        val target = AndroidCompositionTarget(bound, currentConnection)
        val layout = state.chineseLayout
        val options = settings.options
        val request = TypingEngineRequest(
            layout,
            generation = if (layout == ChineseLayout.JYUTPING) 5 else options.generation,
            lazySounds = layout == ChineseLayout.JYUTPING && options.lazySounds,
            wildcard = layout != ChineseLayout.JYUTPING && settings.shapeWildcard,
        )
        var active = engines.current(request)
        val scope = { active.scope }
        val eligible = { settings.allowsLearning(editor) }
        val ranked = InputEngine { current, key ->
            if (current.raw.isEmpty() && key is EngineKey.Insert) active = engines.current(request)
            val result = active.engine.handle(current, key)
            val ordered = learning.rank(result.composition.candidates, scope, eligible())
            result.copy(composition = result.composition.copy(candidates = ordered))
        }
        session = CompositionSession(
            ranked, target,
            candidateCommitted = { learning.record(it, scope, eligible()) },
            phrases = if (options.associatedPhrases) ({ phrases }) else null,
            rankPhrases = { learning.rank(it, { phraseScope }, eligible()) },
            phraseCommitted = { learning.record(it, { phraseScope }, eligible()) },
            revert = input.revert,
        ) {
            candidates?.show(session)
            hardwareCandidates?.show(session)
            changed()
        }
        input.composition = session
    }

    fun bind(
        context: Context, toolbar: TypingToolbar, grid: FrameLayout, keys: View,
        feedback: TypingFeedback, size: TypingPanelSize,
    ) {
        candidates = CandidateViews(
            context, toolbar.results, grid, keys, feedback, ::showCandidateCodes, toolbar::showCandidates, size,
        ).apply { show(session) }
    }

    fun bindHardware(context: Context, strip: android.widget.LinearLayout, feedback: TypingFeedback) {
        hardwareCandidates = CandidateViews(
            context, strip, null, null, feedback, ::showCandidateCodes, {}, numbered = true,
        ).apply { show(session) }
    }

    fun detachHardware() { hardwareCandidates = null }

    fun selectionChanged(selection: EditorSelection, range: CompositionRange?) {
        session?.selectionChanged(selection, range)
    }

    fun dismissFollowUps() { session?.dismissFollowUps() }
    fun confirmLiteral() { session?.literal() }
    fun dismissLookup() = lookup.dismiss()

    fun detachViews() {
        dismissLookup()
        candidates = null
    }

    fun close(finish: Boolean) {
        dismissLookup()
        session?.close(finish)
        session = null
        candidates = null
        hardwareCandidates?.show(null)
    }

    private fun showCandidateCodes(anchor: View, candidate: Candidate) {
        val active = session ?: return
        val revision = active.revision
        val generation = settings.options.generation
        val show: (Pair<CandidateCodes, Int>) -> Unit = { (codes, quickGeneration) ->
            if (session === active && active.revision == revision && anchor.isAttachedToWindow) {
                lookup.show(anchor, candidate.text, codes, quickGeneration)
            }
        }
        if (dictionaries.hasImports()) {
            dictionaries.background({ dictionaries.codes(candidate.text, generation, seedOnly = false) }, show)
        } else {
            show(dictionaries.codes(candidate.text, generation, seedOnly = true))
        }
    }
}
