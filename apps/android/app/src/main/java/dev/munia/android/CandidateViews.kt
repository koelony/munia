package dev.munia.android

import android.content.Context
import android.text.TextUtils
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView

internal class CandidateViews(
    private val context: Context,
    private val strip: LinearLayout,
    private val grid: FrameLayout?,
    private val keys: View?,
    private val feedback: TypingFeedback,
    private val lookup: (View, Candidate) -> Unit,
    private val composingChanged: (Boolean) -> Unit,
    private val size: TypingPanelSize = TypingPanelSize(),
    private val numbered: Boolean = false,
) {
    private var current: CompositionSession? = null
    private val literal = control("", Emphasis.SECONDARY).apply {
        isSingleLine = size.compact
        maxLines = if (size.compact) 1 else 2
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setOnClickListener {
            feedback.tap(this)
            current?.let { it.selectLiteral(it.revision) }
        }
    }
    private val stripResults = context.row()
    private val results = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        addView(stripResults)
    }
    private val expand = control("", Emphasis.SEGMENT).apply {
        setOnClickListener {
            feedback.tap(this)
            current?.let { it.toggleExpanded(it.revision) }
        }
    }

    init {
        strip.addView(literal, LinearLayout.LayoutParams(context.dp(62), context.dp(size.bar)))
        strip.addView(results, LinearLayout.LayoutParams(0, context.dp(size.bar), 1f))
        if (grid != null) strip.addView(expand, LinearLayout.LayoutParams(context.dp(MIN_TOUCH_DP), context.dp(size.bar)))
    }

    fun show(session: CompositionSession?) {
        current = session
        stripResults.removeAllViews()
        grid?.removeAllViews()
        val composition = session?.composition
        val active = composition != null && composition.raw.isNotEmpty()
        val followUps = session?.followUps.orEmpty()
        val showing = active || followUps.isNotEmpty()
        composingChanged(showing)
        strip.visibility = if (showing) View.VISIBLE else View.INVISIBLE
        val expanded = grid != null && active && session?.expanded == true
        keys?.visibility = if (expanded) View.GONE else View.VISIBLE
        grid?.visibility = if (expanded) View.VISIBLE else View.GONE
        if (session == null || composition == null || !showing) return
        literal.visibility = if (active) View.VISIBLE else View.GONE

        val revision = session.revision
        literal.text = if (size.compact) composition.raw else android.text.SpannableString("ABC\n${composition.raw}").apply {
            setSpan(android.text.style.RelativeSizeSpan(.68f), 0, 3, 0)
        }
        literal.contentDescription = context.getString(R.string.keyboard_literal, composition.raw)
        literal.stateDescription = KeyboardDescriptions.composition(composition.display)
        val candidates = session.displayedCandidates
        candidates.take(if (numbered) 9 else 20).forEachIndexed { index, candidate ->
            stripResults.addView(candidateKey(candidate, index, candidates.size, session, revision))
        }
        results.scrollTo(0, 0)
        expand.visibility = if (!active || candidates.isEmpty()) View.GONE else View.VISIBLE
        expand.text = if (expanded) "⌃" else "⌄"
        expand.contentDescription = context.getString(
            if (expanded) R.string.keyboard_close_candidates else R.string.keyboard_more_candidates,
        )
        if (expanded) showGrid(candidates, session, revision)
    }

    private fun showGrid(candidates: List<Candidate>, session: CompositionSession, revision: Long) {
        val columns = ((context.resources.configuration.screenWidthDp - 28) / 52).coerceIn(3, 7)
        val rows = context.column()
        var row = context.row()
        var remaining = columns
        candidates.forEachIndexed { index, candidate ->
            val width = candidate.text.codePointCount(0, candidate.text.length).coerceIn(1, columns)
            if (width > remaining) {
                rows.addView(row)
                row = context.row()
                remaining = columns
            }
            row.addView(candidateKey(candidate, index, candidates.size, session, revision),
                LinearLayout.LayoutParams(0, context.dp(MIN_TOUCH_DP), width.toFloat()))
            row.weightSum = columns.toFloat()
            remaining -= width
        }
        if (row.childCount > 0) rows.addView(row)
        grid?.addView(ScrollView(context).apply { addView(rows) },
            FrameLayout.LayoutParams(-1, context.dp(size.grid)))
    }

    private fun candidateKey(candidate: Candidate, index: Int, total: Int, session: CompositionSession, revision: Long) =
        control(if (numbered) "${index + 1} ${candidate.text}" else candidate.text, if (index == 0) Emphasis.SELECTED else Emphasis.SEGMENT).apply {
            minWidth = context.dp(MIN_TOUCH_DP)
            contentDescription = cantonesePrefix(KeyboardDescriptions.candidate(candidate.text, index, total),
                candidate.text.length)
            setOnClickListener {
                feedback.tap(this)
                session.select(revision, candidate.id)
            }
            setOnLongClickListener {
                if (current === session && session.revision == revision) {
                    feedback.tap(this)
                    lookup(this, candidate)
                }
                true
            }
        }

    private fun control(text: String, emphasis: Emphasis) =
        context.typingButton(text, emphasis) {}.apply {
            isSoundEffectsEnabled = false
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setPadding(context.dp(4), 0, context.dp(4), 0)
            if (size.compact) {
                minimumHeight = context.dp(size.bar)
                minHeight = minimumHeight
                includeFontPadding = false
                textSize = 12f
            }
        }
}
