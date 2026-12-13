package dev.munia.android

import android.graphics.Canvas
import android.graphics.Paint
import androidx.core.graphics.ColorUtils
import kotlin.math.PI
import kotlin.math.sin

/** Samples one contact from the guide clock. Durations stay consistent across different guide loops. */
internal class GuidePress(t: Float, down: Float, up: Float, durationMs: Float) {
    private val sinceDown = (t - down) * durationMs
    private val sinceUp = (t - up) * durationMs
    val ripple = (sinceDown / 300f).coerceIn(0f, 1f)
    val pressure = (sinceDown / 65f).coerceIn(0f, 1f) * (1f - (sinceUp / 72f).coerceIn(0f, 1f))
    private val rebound = ((sinceUp - 72f) / 100f).coerceIn(0f, 1f)
    val scale = 1f - .13f * pressure + .045f * sin(PI * rebound).toFloat()
}

internal fun drawGuideFinger(
    canvas: Canvas, x: Float, y: Float, radius: Float, colors: Brand,
    fill: Paint, stroke: Paint, press: GuidePress, contactX: Float = x, contactY: Float = y,
) {
    val ring = press.ripple
    if (ring > 0f && ring < 1f) {
        stroke.color = colors.slate
        stroke.alpha = (190 * (1f - ring)).toInt()
        stroke.strokeWidth = radius * .18f
        canvas.drawCircle(contactX, contactY, radius * (1.1f + 1.15f * ring), stroke)
    }

    val color = ColorUtils.blendARGB(colors.slate, colors.slateDeep, press.pressure)
    val size = radius * press.scale
    fill.color = color
    fill.alpha = (72 + 134 * press.pressure).toInt()
    canvas.drawCircle(x, y, size, fill)
    fill.alpha = 255
    stroke.color = color
    stroke.strokeWidth = radius * .15f
    stroke.alpha = (183 + 72 * press.pressure).toInt()
    canvas.drawCircle(x, y, size, stroke)
    stroke.alpha = 255
}
