package dev.munia.android

import android.app.AlertDialog
import android.content.Context
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.text.NumberFormat
import kotlin.math.roundToInt

/** "Words and speed" on Home (plan `android-words-and-speed`). A missing number is never guessed. */
internal class SpeedCard(
    private val context: Context,
    private val stats: SpeedStats,
    private val onMeasure: () -> Unit,
) {
    private val colors = context.brand
    private val card = context.brandCard()
    private var shown: SpeedTotals? = null

    val view: LinearLayout = context.column().apply {
        gap(24)
        addView(context.displayLabel(context.getString(R.string.speed_title), 19f).apply { isAccessibilityHeading = true })
        gap(10)
        addView(card, LinearLayout.LayoutParams(-1, -2))
    }

    init {
        refresh()
    }

    fun refresh() {
        val totals = stats.totals
        if (totals == shown) return
        shown = totals
        card.removeAllViews()
        card.addView(words(totals))
        card.gap(13)
        card.deviceRowDivider()
        card.gap(13)
        card.addView(pair(
            speed(R.string.speed_speaking, totals.speakingWpm,
                context.getString(R.string.speed_speaking_empty, SpeedTotals.MIN_SPEAKING_MS / 1000)),
            speed(R.string.speed_typing, totals.typingWpm, context.getString(R.string.speed_typing_empty)),
        ))
        comparison(totals)?.let {
            card.gap(13)
            card.addView(it, LinearLayout.LayoutParams(-1, -2))
        }
        card.gap(13)
        card.addView(context.button(
            context.getString(if (totals.typing == null) R.string.speed_measure else R.string.speed_measure_again),
            Emphasis.SECONDARY, onMeasure,
        ), LinearLayout.LayoutParams(-1, -2))
        if (!totals.isEmpty) {
            card.gap(4)
            card.addView(context.button(context.getString(R.string.speed_reset), Emphasis.SEGMENT, ::confirmReset),
                LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun words(totals: SpeedTotals): View {
        if (totals.words == 0L) return context.column().apply {
            isScreenReaderFocusable = true
            addView(context.label(context.getString(R.string.speed_empty_title), 16f, strong = true))
            gap(4)
            addView(context.label(context.getString(R.string.speed_empty_help), 14f, colors.soft))
        }
        val number = format(totals.words)
        val quantity = totals.words.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return context.largeNumber(
            context.resources.getQuantityString(R.plurals.speed_words_dictated, quantity, number), number, 2.1f,
        )
    }

    private fun speed(title: Int, wpm: Double?, missing: String) = context.column().apply {
        isScreenReaderFocusable = true
        addView(context.label(context.getString(title), 13f, colors.soft, strong = true))
        gap(5)
        addView(if (wpm == null) context.label(missing, 14f, colors.soft) else context.speedLabel(wpm))
    }

    private fun pair(first: View, second: View) = if (context.isNarrow) context.column().apply {
        addView(first)
        gap(13)
        addView(second)
    } else context.row().apply {
        gravity = Gravity.TOP
        weighted(first)
        addView(View(context), LinearLayout.LayoutParams(context.dp(14), 1))
        weighted(second)
    }

    private fun comparison(totals: SpeedTotals): View? {
        totals.timesFaster?.let { times ->
            val number = NumberFormat.getNumberInstance(context.resources.configuration.locales[0]).apply {
                minimumFractionDigits = 1
                maximumFractionDigits = 1
            }.format(times)
            return context.label(context.getString(R.string.speed_times_faster, number), 15f, strong = true).apply {
                setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
                background = context.rounded(colors.surface2, 12)
            }
        }
        if (totals.speakingWpm == null || totals.typing == null || totals.sameLanguage) return null
        return context.label(context.getString(R.string.speed_languages_differ), 14f, colors.soft)
    }

    private fun format(number: Long) =
        NumberFormat.getIntegerInstance(context.resources.configuration.locales[0]).format(number)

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

/** For example "132 words a minute", with the number in large type. */
internal fun Context.speedLabel(wpm: Double, scale: Float = 1.8f): TextView {
    val number = NumberFormat.getIntegerInstance(resources.configuration.locales[0]).format(wpm.roundToInt())
    return largeNumber(getString(R.string.speed_rate, number), number, scale)
}

/** One text, so that each language can put [number] where it belongs and TalkBack reads a sentence. */
private fun Context.largeNumber(copy: String, number: String, scale: Float) = label(copy, 14f, brand.soft).apply {
    val start = copy.indexOf(number)
    text = SpannableString(copy).apply {
        val end = start + number.length
        setSpan(RelativeSizeSpan(scale), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        setSpan(TypefaceSpan(resources.getFont(R.font.goround_bold)), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        setSpan(ForegroundColorSpan(brand.ink), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
}
