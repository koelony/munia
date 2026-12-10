package dev.munia.android

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.Drawable
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.sin

/** Reserved decoration at the end of the shared tab header. */
internal class MuniaScene(context: Context, initiallyLanded: Boolean) : View(context) {
    private fun artwork(id: Int) = requireNotNull(context.getDrawable(id)).mutate()
    private val branches = artwork(R.drawable.desktop_branches).apply { alpha = 110 }
    private val perched = artwork(R.drawable.desktop_munia)
    private val finch = artwork(R.drawable.finch_flight_body)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wing = Path()
    private val coords = FloatArray(24)
    private val wingColor = context.getColor(R.color.finch_wing)
    private val density = resources.displayMetrics.density
    private var progress = if (initiallyLanded) 1f else 0f
    val landed get() = progress == 1f
    private val flight = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1040
        interpolator = LinearInterpolator()
        addUpdateListener {
            progress = it.animatedValue as Float
            invalidate()
        }
    }
    var foreground = false
        set(value) {
            field = value
            if (value) showBird() else if (flight.isStarted) flight.pause()
        }
    private val scaleListener = ValueAnimator.DurationScaleChangeListener { showBird() }

    init { inaccessibleDecoration() }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ValueAnimator.registerDurationScaleChangeListener(scaleListener)
    }

    override fun onDetachedFromWindow() {
        ValueAnimator.unregisterDurationScaleChangeListener(scaleListener)
        flight.cancel()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (foreground && isShown) showBird()
    }

    private fun showBird() {
        if (!ValueAnimator.areAnimatorsEnabled()) {
            flight.cancel()
            progress = 1f
            invalidate()
        } else if (foreground && isShown && !landed) {
            if (flight.isPaused) flight.resume()
            else if (!flight.isStarted) flight.start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        canvas.save()
        canvas.scale(density, density)
        val w = width / density
        canvas.save()
        canvas.translate(w - 108f, -49f)
        drawAsset(canvas, branches, 150, 140)
        canvas.restore()

        val arrival = if (ValueAnimator.areAnimatorsEnabled()) progress else 1f
        val approach = (1f - arrival) * (1f - arrival)
        canvas.translate(w - 42f + 83f * approach, 1f - 7f * sin(Math.PI * arrival).toFloat())
        canvas.scale(-.5f, .5f)
        if (arrival == 1f) {
            drawAsset(canvas, perched, 80, 68)
        } else {
            canvas.rotate(-12 * approach, 42f, 54f)
            drawFinch(canvas, (arrival * 4f) % 1f)
        }
        canvas.restore()
    }

    private fun drawFinch(canvas: Canvas, phase: Float) {
        // Same cubic endpoints and keyframe fractions as finch-wingbeat in finch.css.
        val from: FloatArray
        val to: FloatArray
        val fraction: Float
        when {
            phase < .34f -> { from = folded; to = raised; fraction = phase / .34f }
            phase < .72f -> { from = raised; to = lowered; fraction = (phase - .34f) / .38f }
            else -> { from = lowered; to = folded; fraction = (phase - .72f) / .28f }
        }
        val eased = fraction * fraction * (3 - 2 * fraction)
        for (i in coords.indices) coords[i] = from[i] + eased * (to[i] - from[i])
        wing.rewind()
        wing.moveTo(51f, 33f)
        for (i in coords.indices step 6) wing.cubicTo(coords[i], coords[i+1], coords[i+2],
            coords[i+3], coords[i+4], coords[i+5])
        wing.close()
        paint.color = wingColor
        canvas.save()
        canvas.translate(53f, 31f)
        canvas.skew(-.445f, 0f)
        canvas.translate(-51f, -33f)
        canvas.drawPath(wing, paint)
        canvas.restore()
        drawAsset(canvas, finch, 80, 68)
        canvas.drawPath(wing, paint)
    }

    private fun drawAsset(canvas: Canvas, drawable: Drawable, width: Int, height: Int) {
        drawable.setBounds(0, 0, width, height)
        drawable.draw(canvas)
    }

    private companion object {
        val folded = floatArrayOf(46f,28f,37f,29f,30f,32f,23f,35f,17f,40f,14f,43f,
            21f,44f,31f,43f,39f,40f,45f,39f,50f,37f,51f,33f)
        val raised = floatArrayOf(51f,23f,47f,15f,42f,11f,37f,7f,31f,5f,26f,3f,
            26f,12f,29f,22f,34f,29f,39f,36f,46f,38f,51f,33f)
        val lowered = floatArrayOf(53f,39f,49f,49f,44f,55f,40f,60f,35f,63f,31f,65f,
            30f,55f,32f,47f,34f,42f,38f,36f,45f,30f,51f,33f)
    }
}
