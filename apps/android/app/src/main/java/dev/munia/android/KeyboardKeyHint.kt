package dev.munia.android

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.TypedValue
import android.widget.Button

/** Draw the corner hint without changing the primary text or the accessible key bounds. */
@SuppressLint("ViewConstructor")
internal class HintedLetterButton(context: Context, private val hint: String?, private val tone: Boolean) :
    Button(context) {
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (tone) context.brand.slate else context.brand.soft
        textAlign = Paint.Align.RIGHT
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10f, resources.displayMetrics)
            .coerceAtMost(context.dp(13).toFloat())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val text = hint ?: return
        // Single-line TextView centers its text in a horizontally scrollable layout.
        val x = scrollX + width - paddingRight - context.dp(3).toFloat()
        val y = scrollY + context.dp(5) - hintPaint.ascent()
        canvas.drawText(text, x, y, hintPaint)
        if (tone) canvas.drawLine(x - hintPaint.measureText(text), y + context.dp(1), x, y + context.dp(1), hintPaint)
    }
}
