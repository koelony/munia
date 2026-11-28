package dev.munia.android

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.View
import kotlin.math.cos
import kotlin.math.min

/** One shared backdrop for the activity. Positions are in dp, bird anatomy in desktop SVG units. */
internal class MuniaScene(context: Context) : View(context) {
    private fun artwork(id: Int) = requireNotNull(context.getDrawable(id)).mutate()
    private val branches = artwork(R.drawable.desktop_branches).apply { alpha = 62 }
    private val perched = artwork(R.drawable.desktop_munia)
    private val koel = artwork(R.drawable.flock_koel_body)
    private val koelWing = artwork(R.drawable.flock_koel_wing)
    private val finch = artwork(R.drawable.finch_flight_body)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wing = Path()
    private val coords = FloatArray(24)
    private val wingColor = context.getColor(R.color.finch_wing)
    private val soft = context.getColor(R.color.scenery_branch)
    private val perchColor = context.brand.line
    private val density = resources.displayMetrics.density
    private var lastFrame = 0L
    var elapsed = 0L
    var foreground = false
        set(value) {
            field = value
            lastFrame = 0
            invalidate()
        }
    private val scaleListener = ValueAnimator.DurationScaleChangeListener {
        lastFrame = 0
        invalidate()
    }

    init { inaccessibleDecoration() }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ValueAnimator.registerDurationScaleChangeListener(scaleListener)
    }

    override fun onDetachedFromWindow() {
        ValueAnimator.unregisterDurationScaleChangeListener(scaleListener)
        lastFrame = 0
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val scale = ValueAnimator.getDurationScale()
        val motion = scale > 0 && ValueAnimator.areAnimatorsEnabled()
        val running = motion && foreground && isShown
        val now = SystemClock.uptimeMillis()
        if (running && lastFrame > 0) elapsed += ((now - lastFrame) / scale).toLong()
        lastFrame = if (running) now else 0

        canvas.save()
        canvas.scale(density, density)
        val w = width / density
        val h = height / density
        val branchWidth = min(w * .42f, h * .49f)
        val branchHeight = branchWidth * 340 / 208
        canvas.save()
        canvas.translate(w - branchWidth + 2, h - branchHeight + 6)
        drawAsset(canvas, branches, branchWidth.toInt(), branchHeight.toInt())
        canvas.restore()

        if (motion) {
            lanes.forEachIndexed { index, lane ->
                val progress = (elapsed + lane.offset) % lane.period / lane.period.toFloat()
                val x = -lane.size + progress * (w + lane.size)
                val y = h * ((index + .5f) / 3) - lane.size / 2 + 7 - 14 * progress
                canvas.save()
                canvas.translate(x, y)
                if (index == 1) {
                    canvas.scale(lane.size / 80, lane.size / 80)
                    drawFinch(canvas, (elapsed % lane.beat) / lane.beat.toFloat(), silhouette = true)
                } else {
                    canvas.scale(lane.size / 672, lane.size / 672)
                    drawKoel(canvas, lane)
                }
                canvas.restore()
            }
        }
        // The 40dp headline bird faces left and lands once, across page changes.
        canvas.translate(w - 68, 3f)
        paint.color = perchColor
        canvas.drawRect(7f, 31f, 49f, 32f, paint)
        val arrival = if (motion) ((elapsed - 200) / 1080f).coerceIn(0f, 1f) else 1f
        canvas.translate(48 + 31 * (1 - arrival), 4 - 4 * kotlin.math.sin(Math.PI * arrival).toFloat())
        canvas.scale(-.5f, .5f)
        if (arrival == 1f) {
            drawAsset(canvas, perched, 80, 68)
        } else if (arrival > 0) {
            canvas.rotate(-14 * (1 - arrival), 42f, 54f)
            drawFinch(canvas, ((elapsed - 200) % 230) / 230f, silhouette = false)
        }
        canvas.restore()
        if (running) postInvalidateDelayed(32)
    }

    private fun drawKoel(canvas: Canvas, lane: Lane) {
        // artwork.css flaps the far wing 60ms ahead about the same shoulder.
        fun flap(offset: Int) {
            val phase = ((elapsed + offset) % (2 * lane.beat)) / lane.beat.toDouble()
            val yScale = (.09 + .91 * cos(Math.PI * phase)).toFloat()
            canvas.scale(1f, yScale, 478f, 348f)
            drawAsset(canvas, koelWing, 672, 612)
        }
        koel.alpha = lane.alpha
        koelWing.alpha = lane.alpha
        canvas.save()
        canvas.translate(26f, -2f)
        canvas.rotate(16f, 478f, 348f)
        flap(60)
        canvas.restore()
        drawAsset(canvas, koel, 672, 612)
        canvas.save()
        flap(0)
        canvas.restore()
    }

    private fun drawFinch(canvas: Canvas, phase: Float, silhouette: Boolean) {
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
        paint.color = if (silhouette) soft else wingColor
        paint.alpha = if (silhouette) 64 else 255
        canvas.save()
        canvas.translate(53f, 31f)
        canvas.skew(-.445f, 0f)
        canvas.translate(-51f, -33f)
        canvas.drawPath(wing, paint)
        canvas.restore()
        val body = if (silhouette) flockFinch else finch
        drawAsset(canvas, body, 80, 68)
        canvas.drawPath(wing, paint)
    }

    private val flockFinch = artwork(R.drawable.finch_flight_body).apply { setTint(soft); alpha = 64 }

    private fun drawAsset(canvas: Canvas, drawable: Drawable, width: Int, height: Int) {
        drawable.setBounds(0, 0, width, height)
        drawable.draw(canvas)
    }

    private data class Lane(val size: Float, val period: Int, val offset: Int, val beat: Int, val alpha: Int)

    private companion object {
        val lanes = listOf(Lane(56f, 18000, 9000, 420, 76), Lane(51f, 25000, 17000, 370, 64),
            Lane(46f, 21000, 5000, 460, 56))
        val folded = floatArrayOf(46f,28f,37f,29f,30f,32f,23f,35f,17f,40f,14f,43f,
            21f,44f,31f,43f,39f,40f,45f,39f,50f,37f,51f,33f)
        val raised = floatArrayOf(51f,23f,47f,15f,42f,11f,37f,7f,31f,5f,26f,3f,
            26f,12f,29f,22f,34f,29f,39f,36f,46f,38f,51f,33f)
        val lowered = floatArrayOf(53f,39f,49f,49f,44f,55f,40f,60f,35f,63f,31f,65f,
            30f,55f,32f,47f,34f,42f,38f,36f,45f,30f,51f,33f)
    }
}
