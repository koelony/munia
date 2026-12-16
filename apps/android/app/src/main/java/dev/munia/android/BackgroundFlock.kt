package dev.munia.android

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.os.SystemClock
import android.view.View
import kotlin.math.cos
import kotlin.math.min

/** Faint, staggered passes using the same Koel art and wing motion as the desktop and sites. */
internal class BackgroundFlock(context: Context) : View(context) {
    private val lanes = listOf(
        Lane(72f, .42f, 11_000, 16_000, 1_100, 420, 108),
        Lane(79f, .68f, 12_000, 17_000, 3_600, 370, 126),
        Lane(61f, .86f, 13_000, 19_000, 1_900, 460, 112),
    )
    private val density = resources.displayMetrics.density
    private var visible = false
    private var flightTop = 0
    private var flightBottom = 0
    private var durationScale = 0f
    private var lastFrame = 0L
    private var elapsed = 0.0
    var foreground = false
        set(value) {
            field = value
            updateMotion()
        }

    private val frame = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            elapsed += (now - lastFrame) / durationScale.toDouble()
            lastFrame = now
            invalidate()
            postDelayed(this, FRAME_MS)
        }
    }
    private val scaleListener = ValueAnimator.DurationScaleChangeListener { post { updateMotion() } }

    init { inaccessibleDecoration() }

    fun setFlightArea(top: Int, bottom: Int) {
        if (top == flightTop && bottom == flightBottom) return
        flightTop = top
        flightBottom = bottom
        invalidate()
    }

    fun restart() {
        elapsed = 0.0
        updateMotion()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ValueAnimator.registerDurationScaleChangeListener(scaleListener)
    }

    override fun onDetachedFromWindow() {
        visible = false
        updateMotion()
        ValueAnimator.unregisterDurationScaleChangeListener(scaleListener)
        super.onDetachedFromWindow()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        visible = isVisible
        updateMotion()
    }

    private fun updateMotion() {
        removeCallbacks(frame)
        durationScale = if (foreground && visible && ValueAnimator.areAnimatorsEnabled()) {
            ValueAnimator.getDurationScale()
        } else 0f
        if (durationScale > 0f) {
            lastFrame = SystemClock.uptimeMillis()
            postDelayed(frame, FRAME_MS)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (durationScale <= 0f || flightBottom <= flightTop) return
        val widthDp = width / density
        val heightDp = (flightBottom - flightTop) / density
        canvas.save()
        canvas.clipRect(0, flightTop, width, flightBottom)
        canvas.translate(0f, flightTop.toFloat())
        canvas.scale(density, density)
        lanes.forEach { lane ->
            val time = (elapsed + lane.offset) % lane.cycle
            if (time >= lane.crossing) return@forEach
            val progress = (time / lane.crossing).toFloat()
            val size = min(lane.size, heightDp * .18f)
            val x = -size + progress * (widthDp + size)
            val bob = 2 * cos(2 * Math.PI * time / 5_500).toFloat()
            val y = heightDp * lane.center - size / 2 + bob + 3 - 6 * progress
            canvas.save()
            canvas.translate(x, y)
            canvas.scale(size / 672, size / 672)
            drawBird(canvas, lane, time)
            canvas.restore()
        }
        canvas.restore()
    }

    private fun drawBird(canvas: Canvas, lane: Lane, time: Double) {
        fun flap(timeOffset: Int) {
            val phase = ((time + timeOffset) % (2 * lane.beat)) / lane.beat
            val yScale = (.09 + .91 * cos(Math.PI * phase)).toFloat()
            canvas.scale(1f, yScale, 478f, 348f)
            lane.wing.draw(canvas)
        }

        canvas.save()
        canvas.translate(26f, -2f)
        canvas.rotate(16f, 478f, 348f)
        flap(60)
        canvas.restore()
        lane.body.draw(canvas)
        canvas.save()
        flap(0)
        canvas.restore()
    }

    private inner class Lane(
        val size: Float,
        val center: Float,
        val crossing: Long,
        val cycle: Long,
        val offset: Long,
        val beat: Int,
        alpha: Int,
    ) {
        val body = artwork(R.drawable.flock_koel_body, alpha)
        val wing = artwork(R.drawable.flock_koel_wing, alpha)

        private fun artwork(id: Int, opacity: Int) = requireNotNull(context.getDrawable(id)).mutate().apply {
            setBounds(0, 0, 672, 612)
            setTint(context.brand.soft)
            alpha = opacity
        }
    }

    private companion object {
        const val FRAME_MS = 48L
    }
}
