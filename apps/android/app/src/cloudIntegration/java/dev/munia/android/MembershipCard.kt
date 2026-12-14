package dev.munia.android

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Typeface
import android.graphics.text.LineBreaker
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.toColorInt
import androidx.core.graphics.withSave
import androidx.core.graphics.withScale
import kotlin.math.roundToInt

/**
 * The Koelony membership card, matching the one on the account website. Its print keeps the same
 * proportions and colours at every size, font scale and theme, like a real card.
 */
@SuppressLint("ViewConstructor")
internal class MembershipCard(
    context: Context,
    lite: Boolean,
    private val name: String,
    private val since: String,
) : View(context) {
    private val plan = if (lite) "Lite" else "Free"
    private val art = requireNotNull(
        ContextCompat.getDrawable(context, if (lite) R.drawable.membership_card_lite else R.drawable.membership_card_free),
    )
    private val ink = (if (lite) "#FAF8F4" else "#2A2926").toColorInt()
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val display = resources.getFont(R.font.goround_bold)

    init {
        contentDescription = listOf(context.getString(R.string.membership_card, plan, name), since)
            .filter(String::isNotEmpty).joinToString(". ")
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val width = MeasureSpec.getSize(widthSpec).coerceAtMost(context.dp(400))
        setMeasuredDimension(width, (width * HEIGHT / WIDTH).roundToInt())
    }

    private fun paint(size: Float, face: Typeface) = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
        textSize = size
        typeface = face
        color = ink
    }

    /** Draws a block whose last line sits on [bottom], and returns its top. */
    private fun Canvas.print(copy: String, bottom: Float, paint: TextPaint, width: Int, lines: Int = 1): Float {
        if (copy.isEmpty()) return bottom
        val layout = StaticLayout.Builder.obtain(copy, 0, copy.length, paint, width)
            .setIncludePad(false).setMaxLines(lines).setEllipsize(TextUtils.TruncateAt.END)
            .setBreakStrategy(LineBreaker.BREAK_STRATEGY_BALANCED).build()
        val top = bottom - layout.height
        withSave {
            translate(MARGIN, top)
            layout.draw(this)
        }
        return top
    }

    override fun onDraw(canvas: Canvas) {
        art.setBounds(0, 0, width, height)
        art.draw(canvas)
        canvas.withScale(width / WIDTH, width / WIDTH) {
            val long = name.codePointCount(0, name.length) > 16
            var y = print(since, 486f, paint(31.2f, medium), 500)
            if (since.isNotEmpty()) y -= 12f
            y = print(name, y, paint(if (long) 29.1f else 42.8f, medium), 394, lines = 2)
            print(plan, y - 10f, paint(89.9f, display).apply { letterSpacing = -0.035f }, 394)
        }
    }

    private companion object {
        // The art's viewport: an ID-1 card plus its bottom edge.
        const val WIDTH = 856f
        const val HEIGHT = 544f
        const val MARGIN = 55.6f
    }
}
