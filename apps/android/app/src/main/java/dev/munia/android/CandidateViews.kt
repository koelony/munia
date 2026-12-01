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
    private val grid: FrameLayout,
    private val keys: View,
    private val feedback: TypingFeedback,
    private val composingChanged: (Boolean) -> Unit,
) {
    fun show(session: CompositionSession?) {
        strip.removeAllViews()
        grid.removeAllViews()
        val composition = session?.composition
        val active = composition != null && composition.raw.isNotEmpty()
        composingChanged(active)
        val expanded = active && session?.expanded == true
        keys.visibility = if (expanded) View.GONE else View.VISIBLE
        grid.visibility = if (expanded) View.VISIBLE else View.GONE
        if (session == null || composition == null || !active) return

        val revision = session.revision
        val literal = control(composition.raw, Emphasis.SECONDARY) { session.selectLiteral(revision) }.apply {
            text = android.text.SpannableString("ABC\n${composition.raw}").apply {
                setSpan(android.text.style.RelativeSizeSpan(.68f), 0, 3, 0)
            }
            isSingleLine = false
            maxLines = 2
            contentDescription = context.getString(R.string.keyboard_literal, composition.raw)
        }
        strip.addView(literal, LinearLayout.LayoutParams(context.dp(62), context.dp(MIN_TOUCH_DP)))
        val candidates = composition.candidates
        strip.addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(context.row().apply {
                candidates.take(20).forEachIndexed { index, candidate ->
                    addView(candidateKey(candidate, index, session, revision))
                }
            })
        }, LinearLayout.LayoutParams(0, context.dp(MIN_TOUCH_DP), 1f))
        if (candidates.isNotEmpty()) {
            val action = control(if (expanded) "⌃" else "⌄", Emphasis.SEGMENT) {
                session.toggleExpanded(revision)
            }.apply {
                contentDescription = context.getString(
                    if (expanded) R.string.keyboard_close_candidates else R.string.keyboard_more_candidates,
                )
            }
            strip.addView(action, LinearLayout.LayoutParams(context.dp(36), context.dp(MIN_TOUCH_DP)))
        }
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
            row.addView(candidateKey(candidate, index, session, revision),
                LinearLayout.LayoutParams(0, context.dp(MIN_TOUCH_DP), width.toFloat()))
            row.weightSum = columns.toFloat()
            remaining -= width
        }
        if (row.childCount > 0) rows.addView(row)
        grid.addView(ScrollView(context).apply { addView(rows) },
            FrameLayout.LayoutParams(-1, context.dp(208)))
    }

    private fun candidateKey(candidate: Candidate, index: Int, session: CompositionSession, revision: Long) =
        control(candidate.text, if (index == 0) Emphasis.SELECTED else Emphasis.SEGMENT) {
            session.select(revision, candidate.id)
        }

    private fun control(text: String, emphasis: Emphasis, action: () -> Unit) =
        context.button(text, emphasis) {}.apply {
            isSoundEffectsEnabled = false
            setOnClickListener {
                feedback.tap(this)
                action()
            }
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setPadding(context.dp(4), 0, context.dp(4), 0)
        }
}
