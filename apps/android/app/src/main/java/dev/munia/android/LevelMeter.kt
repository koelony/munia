package dev.munia.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import kotlin.math.log10

/**
 * A quiet input meter for the recording state: rounded bars that scroll left as levels arrive, like
 * the desktop capsule waveform. It only reports input; it has no idle animation.
 */
internal class LevelMeter(context: Context, private val bars: Int = BARS) : View(context) {
    private val levels = FloatArray(bars)
    private var head = 0
    private val bar = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.brand.slate }
    private val floor = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.brand.line }

    init { inaccessibleDecoration() }

    fun setLevelColor(color: Int) {
        paint.color = color
        invalidate()
    }

    fun reset() {
        levels.fill(0f)
        head = 0
        invalidate()
    }

    /** [peak] is the absolute PCM16 peak since the previous call. */
    fun push(peak: Int) {
        levels[head] = normalize(peak)
        head = (head + 1) % bars
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val step = width / bars.toFloat()
        val thickness = step * .55f
        val middle = height / 2f
        val minimum = thickness
        for (index in 0 until bars) {
            val level = levels[(head + index) % bars]
            val extent = maxOf(minimum, level * height)
            val left = index * step + (step - thickness) / 2
            bar.set(left, middle - extent / 2, left + thickness, middle + extent / 2)
            canvas.drawRoundRect(bar, thickness / 2, thickness / 2, if (level > 0.02f) paint else floor)
        }
    }

    companion object {
        const val BARS = 28

        /** Maps -54..0 dBFS onto 0..1 so quiet speech still moves the meter. */
        fun normalize(peak: Int): Float {
            if (peak <= 0) return 0f
            val dbfs = 20 * log10(peak / 32768f)
            return ((dbfs + 54) / 54).coerceIn(0f, 1f)
        }
    }
}
