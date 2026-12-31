package dev.munia.android

import android.app.AlertDialog
import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import java.text.NumberFormat
import kotlin.math.roundToLong

/** Words dictated and speaking speed on Home. A missing number is never guessed. */
internal class SpeedCard(private val context: Context, private val stats: SpeedStats) {
    private val colors = context.brand
    private val card = context.brandCard()
    private var shown: SpeedTotals? = null
    private val reset = context.button(context.getString(R.string.speed_reset), Emphasis.SEGMENT, ::confirmReset)

    val view: LinearLayout = context.column().apply {
        gap(24)
        addView(context.row().apply {
            minimumHeight = context.dp(MIN_TOUCH_DP)
            weighted(context.displayLabel(context.getString(R.string.speed_title), 19f).apply { isAccessibilityHeading = true })
            addView(reset)
        })
        gap(2)
        addView(card, LinearLayout.LayoutParams(-1, -2))
    }

    init {
        refresh()
    }

    fun refresh() {
        val totals = stats.totals
        if (totals == shown) return
        shown = totals
        reset.visibility = if (totals.isEmpty) View.INVISIBLE else View.VISIBLE
        card.removeAllViews()
        if (totals.isEmpty) {
            card.addView(context.label(context.getString(R.string.speed_empty_help), 14f, colors.soft))
            return
        }
        val quantity = totals.words.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val words = number(totals.words, context.resources.getQuantityString(R.plurals.speed_words_label, quantity))
        val speed = totals.speakingWpm?.let { number(it.roundToLong(), context.getString(R.string.speed_rate_label)) }
            ?: context.label(context.getString(R.string.speed_speaking_empty, SpeedTotals.MIN_SPEAKING_MS / 1000), 14f, colors.soft)
        if (context.isNarrow) {
            card.addView(words)
            card.gap(10)
            card.addView(speed)
        } else card.addView(context.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            weighted(words)
            addView(View(context), LinearLayout.LayoutParams(context.dp(14), 1))
            weighted(speed)
        })
    }

    /** A large number over what it counts. TalkBack reads the two together. */
    private fun number(value: Long, caption: String) = context.column().apply {
        isScreenReaderFocusable = true
        val format = NumberFormat.getIntegerInstance(context.resources.configuration.locales[0])
        addView(context.displayLabel(format.format(value), 24f))
        gap(2)
        addView(context.label(caption, 14f, colors.soft))
    }

    private fun confirmReset() {
        AlertDialog.Builder(context)
            .setTitle(R.string.speed_reset_title)
            .setMessage(R.string.speed_reset_message)
            .setNegativeButton(R.string.floating_bubble_cancel, null)
            .setPositiveButton(R.string.speed_reset) { _, _ ->
                stats.reset()
                refresh()
            }
            .show()
    }
}

/** No room for a row, on a small screen or with large text. */
internal val Context.isNarrow get() = resources.configuration.run { screenWidthDp / fontScale < 300 }
