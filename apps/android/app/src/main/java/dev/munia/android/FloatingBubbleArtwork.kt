package dev.munia.android

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Draws the bubble and its hints on a non-touchable surface. Input stays in two small windows. */
internal class FloatingBubbleArtwork(
    context: Context,
    private val screenCoordinates: Boolean = true,
    private val motionAllowed: () -> Boolean = ValueAnimator::areAnimatorsEnabled,
) : View(context) {
    private val colors = context.brand
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val oval = RectF()
    private val x = Spring(420f, 30f, step = .5f, axis = "x")
    private val y = Spring(420f, 30f, step = .5f)
    private val visible = Spring(380f, 22f)
    private val press = Spring(380f, 22f, 1f)
    private val dragX = Spring(520f, 28f, axis = "x")
    private val dragY = Spring(520f, 28f, axis = "y")
    private val reveal = Spring(360f, 30f)
    private val dim = Spring(250f, 28f, 1f)
    private val loudness = Spring(300f, 24f)
    private val channels = listOf(x, y, visible, press, dragX, dragY, reveal, dim, loudness)
    private var showing = false
    private var hiding: (() -> Unit)? = null
    private var phaseAnimator: ValueAnimator? = null
    private var phase = 0f
    private var phasePose = BubblePose.IDLE
    private var pose = BubblePose.IDLE
    private var connectionAlert = false
    private val screenLocation = IntArray(2)
    private var mode = VoiceMode.DICTATE
    private var edge = BubbleEdge.RIGHT
    private var size = BUBBLE_SIZE_DEFAULT_DP.toFloat()
    private var idleHints = true
    private var verticalHints = true
    private var picked: BubbleAction? = null
    private var direction = BubbleGestureOutcome.NONE
    private val mic = icon(R.drawable.ic_microphone)
    private val translate = icon(R.drawable.ic_translate)
    private val settings = icon(R.drawable.ic_nav_settings)
    private val cancel = icon(R.drawable.ic_bubble_cancel)
    private val body = Path().apply {
        moveTo(5f,44f); lineTo(20f,36f); cubicTo(26f,29f,35f,25f,45f,24f)
        cubicTo(49f,16f,55f,13f,62f,14f); cubicTo(70f,14f,74f,20f,72f,27f)
        cubicTo(71f,31f,68f,34f,65f,36f); cubicTo(61f,46f,53f,51f,42f,50f)
        cubicTo(33f,50f,27f,47f,23f,43f); lineTo(8f,49f); close()
    }
    private val wing = Path().apply {
        moveTo(51f,33f); cubicTo(46f,28f,37f,29f,30f,32f); cubicTo(23f,35f,17f,40f,14f,43f)
        cubicTo(21f,44f,31f,43f,39f,40f); cubicTo(45f,39f,50f,37f,51f,33f); close()
    }
    private val cheek = Path().apply {
        moveTo(53f,24f); cubicTo(56f,18f,64f,17f,69f,20f); cubicTo(69f,25f,64f,29f,58f,28f)
        quadTo(54f,27f,53f,24f); close()
    }
    private val beak = Path().apply {
        moveTo(71f,19f); lineTo(78f,24f); lineTo(68f,28f); cubicTo(68f,25f,69f,21f,71f,19f); close()
    }
    private val legs = Path().apply {
        moveTo(40f,46f); lineTo(40f,51f); quadTo(40f,53f,37f,54f)
        moveTo(48f,46f); lineTo(47f,51f); quadTo(47f,53f,44f,54f)
    }
    private val tick = PathMeasure(Path().apply {
        moveTo(-9f,1f); lineTo(-3f,7f); lineTo(9f,-6f)
    }, false)
    private val drawnTick = Path()

    init {
        inaccessibleDecoration()
        setWillNotDraw(false)
        visible.animation.addEndListener { _, cancelled, _, _ ->
            if (!cancelled && !showing) hiding?.also { hiding = null }?.invoke()
        }
    }

    fun showAt(cx: Float, cy: Float, sizeDp: Int, side: BubbleEdge, tucked: Boolean, immediate: Boolean = false, immediateY: Boolean = immediate) {
        size = sizeDp.toFloat()
        edge = side
        val entering = !showing
        showing = true
        hiding = null
        if (entering && visible.value == 0f) {
            x.move(cx + side.outward * 50f * density, immediate = true)
            y.move(cy, immediate = true)
        }
        val animation = if (entering) "appear" else if (tucked) "idle_tuck" else "dock"
        x.move(cx + if (tucked) side.outward * size * BUBBLE_TUCK_FRACTION * density else 0f, immediate, animation)
        y.move(cy, immediateY)
        visible.move(1f, immediate)
        dim.move(if (tucked) .62f else 1f)
        invalidate()
    }

    fun hide(done: () -> Unit) {
        if (!showing) return
        showing = false
        hiding = done
        release()
        stopPhase()
        if (motionAllowed() && visible.value > .01f) {
            x.move(x.value + edge.outward * 50f * density, cause = "hide")
            visible.move(0f)
        } else {
            visible.move(0f, immediate = true)
            hiding = null
            done()
        }
    }

    fun stage(next: BubblePose, nextMode: VoiceMode, connectionAlert: Boolean = false) {
        if (pose != next) {
            pose = next
            phase = 0f
            if (next == BubblePose.DONE && motionAllowed()) press.move(1.13f, immediate = true)
            press.move(1f)
            if (next != BubblePose.RECORDING) loudness.move(0f)
        }
        mode = nextMode
        this.connectionAlert = connectionAlert
        updatePhase()
        invalidate()
    }

    fun setInputLevel(level: Float) {
        if (pose == BubblePose.RECORDING) loudness.move(level)
    }

    fun pressed() = press.move(.93f)

    fun lift() {
        press.move(1.14f)
        reveal.move(0f)
        dragX.move(0f, immediate = true)
        dragY.move(0f, immediate = true)
    }

    fun dragTo(cx: Float, cy: Float) {
        x.move(cx, immediate = true)
        y.move(cy, immediate = true)
    }

    fun gesture(offset: BubbleOffset, showHints: Boolean, idle: Boolean, selection: BubbleAction?,
        gesture: BubbleGestureOutcome, includeVertical: Boolean = true) {
        dragX.move(offset.x, immediate = true)
        dragY.move(offset.y, immediate = true)
        idleHints = idle
        verticalHints = includeVertical
        picked = selection
        direction = gesture
        reveal.move(if (showHints) 1f else 0f)
        invalidate()
    }

    fun release() {
        press.move(1f)
        reveal.move(0f)
        dragX.move(0f, cause = "gesture_release")
        dragY.move(0f, cause = "gesture_release")
        picked = null
        invalidate()
    }

    fun motionChanged() {
        if (!motionAllowed()) {
            channels.forEach(Spring::snap)
            if (!showing) hiding?.also { hiding = null }?.invoke()
        }
        updatePhase()
        invalidate()
    }

    fun dispose() {
        hiding = null
        showing = false
        channels.forEach(Spring::cancel)
        visible.move(0f, immediate = true)
        stopPhase()
    }

    internal val animationRunning get() = phaseAnimator?.isRunning == true || channels.any { it.animation.isRunning }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updatePhase()
    }

    override fun onDetachedFromWindow() {
        dispose()
        super.onDetachedFromWindow()
    }

    private fun updatePhase() {
        val animate = showing && motionAllowed() && (pose == BubblePose.WORKING || pose == BubblePose.DONE)
        if (!animate) {
            stopPhase()
            return
        }
        if (phasePose == pose) return
        stopPhase()
        phasePose = pose
        phaseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (pose == BubblePose.DONE) 620 else 71_400
            repeatCount = if (pose == BubblePose.WORKING) ValueAnimator.INFINITE else 0
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun stopPhase() {
        phaseAnimator?.cancel()
        phaseAnimator = null
        phasePose = BubblePose.IDLE
    }

    override fun onDraw(canvas: Canvas) {
        val shown = visible.value.coerceIn(0f, 1f)
        if (shown <= .001f) return
        // WindowManager can apply a resize or move after the gesture has advanced.
        // Translate from the window's current frame so that either frame draws at the same screen position.
        if (screenCoordinates) getLocationOnScreen(screenLocation)
        canvas.save()
        canvas.translate(-screenLocation[0].toFloat(), -screenLocation[1].toFloat())
        canvas.scale(density, density)
        val hint = reveal.value.coerceIn(0f, 1f)
        if (hint > .01f) drawHints(canvas, hint * shown)
        canvas.translate((x.value + dragX.value) / density, (y.value + dragY.value) / density)
        val scale = visible.value * press.value * size / 56f
        canvas.scale(scale, scale)
        drawBubble(canvas, shown * dim.value)
        canvas.restore()
    }

    private fun drawBubble(canvas: Canvas, opacity: Float) {
        val rec = pose == BubblePose.RECORDING
        val work = pose == BubblePose.WORKING
        val done = pose == BubblePose.DONE
        val blue = mode == VoiceMode.TRANSLATE
        val darkBlue = 0xff2c475f.toInt()
        val fillColor = when {
            done || rec && blue -> SLATE
            rec -> RED
            else -> colors.surface
        }
        val borderColor = when {
            done || rec && blue -> darkBlue
            rec -> 0xffb01b16.toInt()
            else -> colors.cardEdge
        }
        if (rec) {
            val ring = if (blue) SOFT_BLUE else RED
            circle(canvas, 0f, 0f, 28f * (1.12f + loudness.value * .55f), ring, .20f * opacity)
        }
        if (done) {
            if (!motionAllowed()) {
                stroke(RING_BLUE, 1.5f, opacity * .72f)
                canvas.drawCircle(0f, 0f, 32f, paint)
            } else if (phase < 1f) {
                val progress = 1f - (1f - phase) * (1f - phase)
                stroke(RING_BLUE, 2.5f, opacity * .9f * (1f - progress))
                canvas.drawCircle(0f, 0f, 28 * (.95f + .8f * progress), paint)
            }
        }
        paint.setShadowLayer(8f, 0f, 5f, (72 * opacity).toInt() shl 24)
        circle(canvas, edge.outward * 2f, 3f, 28f, borderColor, opacity)
        paint.clearShadowLayer()
        circle(canvas, 0f, 0f, 28f, fillColor, opacity)
        stroke(borderColor, 1f, opacity)
        canvas.drawCircle(0f, 0f, 27.5f, paint)
        if (work) {
            stroke(if (blue) colors.slate else RED, 2.6f, opacity)
            oval.set(-32f, -32f, 32f, 32f)
            canvas.drawArc(oval, (phase * 71_400f / 1050f * 360f) % 360f - 90, 105f, false, paint)
        }
        if (done) {
            val progress = if (motionAllowed()) ((phase * 620f - 80f) / 300f).coerceIn(0f, 1f) else 1f
            drawnTick.reset()
            if (tick.getSegment(0f, tick.length * progress, drawnTick, true)) {
                stroke(Color.WHITE, 3f, opacity)
                canvas.drawPath(drawnTick, paint)
            }
        } else drawBird(canvas, rec, work, blue, opacity)
        if (pose == BubblePose.ERROR || connectionAlert) {
            // The inward corner stays visible when the bubble tucks into the edge.
            val cx = edge.outward * if (connectionAlert) -20f else 20f
            circle(canvas, cx, -20f, 8.5f, RED, opacity)
            text(canvas, "!", cx, -16.4f, 11f, Color.WHITE, opacity, Paint.Align.CENTER)
        }
    }

    private fun drawBird(canvas: Canvas, recording: Boolean, working: Boolean, blue: Boolean, opacity: Float) {
        val motion = if (working && motionAllowed()) (1f - cos((phase * 105f * 2 * PI).toFloat())) / 2f else 0f
        val level = if (recording) loudness.value else 0f
        val wingColor = when {
            recording && blue -> 0xffb9c9d8.toInt()
            recording -> 0xfff3b9b5.toInt()
            colors == Brand.dark -> 0xff9c9183.toInt()
            else -> 0xff655b4f.toInt()
        }
        val headColor = when {
            recording && blue -> 0xff263e53.toInt()
            recording -> 0xff8d1512.toInt()
            colors == Brand.dark -> 0xff706558.toInt()
            else -> 0xfffaf4ea.toInt()
        }
        canvas.save()
        canvas.translate(0f, -motion * 2.5f)
        canvas.scale(-edge.outward * .53f * (1f + level * .06f), .53f * (1f + level * .06f))
        canvas.rotate(-level * 9f)
        canvas.translate(-40f, -32f)
        stroke(wingColor, 1.5f, opacity)
        canvas.drawPath(legs, paint)
        fill(if (recording) Color.WHITE else if (colors == Brand.dark) 0xfff4f1ea.toInt() else 0xff0c0c0c.toInt(), opacity)
        canvas.drawPath(body, paint)
        canvas.save()
        canvas.rotate(motion * 38f, 50f, 33f)
        canvas.scale(1f, 1f - 1.9f * motion, 50f, 33f)
        fill(wingColor, opacity)
        canvas.drawPath(wing, paint)
        canvas.restore()
        fill(headColor, opacity)
        canvas.drawPath(cheek, paint)
        circle(canvas, 62f, 22f, 1.8f, if (recording || colors == Brand.dark) Color.WHITE else 0xff24201b.toInt(), opacity)
        fill(if (recording && blue) 0xffff8b84.toInt() else if (recording) 0xffffd8d4.toInt() else RED, opacity)
        canvas.drawPath(beak, paint)
        canvas.restore()
    }

    private fun drawHints(canvas: Canvas, opacity: Float) {
        val cx = x.value / density
        val cy = y.value / density
        val distance = (46f + size * .58f) * reveal.value
        if (verticalHints) {
            drawHint(canvas, cx, cy - distance, if (idleHints) translate else cancel,
                if (idleHints) BubbleAction.TRANSLATE else BubbleAction.CANCEL, opacity, BubbleGestureOutcome.UP)
            drawHint(canvas, cx, cy + distance, if (idleHints) mic else cancel,
                if (idleHints) BubbleAction.DICTATE else BubbleAction.CANCEL, opacity, BubbleGestureOutcome.DOWN)
        }
        if (idleHints) drawHint(canvas, cx - edge.outward * distance, cy, settings, BubbleAction.SETTINGS, opacity, direction)
    }

    private fun drawHint(
        canvas: Canvas, cx: Float, cy: Float, icon: Drawable, action: BubbleAction, opacity: Float, hintDirection: BubbleGestureOutcome,
    ) {
        val selected = picked == action && (action != BubbleAction.CANCEL || hintDirection == direction)
        val above = action == BubbleAction.SETTINGS
        val radius = 21f * (.82f + .18f * size / 56f) * (.5f + .5f * reveal.value) * if (selected) 1.14f else 1f
        val accent = when (action) {
            BubbleAction.TRANSLATE -> SLATE
            BubbleAction.SETTINGS -> 0xff6b665e.toInt()
            else -> RED
        }
        circle(canvas, cx, cy, radius, if (selected) accent else colors.surface, opacity)
        if (!selected) {
            stroke(colors.cardEdge, 1f, opacity)
            canvas.drawCircle(cx, cy, radius, paint)
        }
        canvas.save()
        canvas.translate(cx, cy)
        canvas.scale(radius / 21f, radius / 21f)
        icon.alpha = (255 * opacity).toInt()
        icon.setTint(if (selected) Color.WHITE else colors.ink)
        icon.draw(canvas)
        canvas.restore()
        if (!selected) return
        val label = when (action) {
            BubbleAction.DICTATE -> R.string.floating_bubble_dictate
            BubbleAction.TRANSLATE -> R.string.floating_bubble_translate
            BubbleAction.SETTINGS -> R.string.floating_bubble_hint_settings
            else -> R.string.floating_bubble_cancel
        }.let(context::getString)
        paint.textSize = 12.5f
        paint.typeface = Typeface.DEFAULT_BOLD
        val width = paint.measureText(label) + 18f
        val left = if (above) cx - width / 2f else if (edge == BubbleEdge.RIGHT) cx - radius - 8f - width else cx + radius + 8f
        val top = if (above) cy - radius - 28f else cy - 12f
        oval.set(left, top, left + width, top + 24f)
        fill(colors.surface, opacity)
        canvas.drawRoundRect(oval, 8f, 8f, paint)
        stroke(colors.cardEdge, 1f, opacity)
        canvas.drawRoundRect(oval, 8f, 8f, paint)
        text(canvas, label, left + width / 2f, top + 16f, 12.5f, colors.ink, opacity, Paint.Align.CENTER)
    }

    private fun icon(id: Int) = checkNotNull(context.getDrawable(id)).mutate().apply { setBounds(-10, -10, 10, 10) }

    private fun circle(canvas: Canvas, cx: Float, cy: Float, radius: Float, color: Int, alpha: Float) {
        fill(color, alpha)
        canvas.drawCircle(cx, cy, radius, paint)
    }

    private fun text(canvas: Canvas, value: String, cx: Float, cy: Float, size: Float, color: Int, alpha: Float, align: Paint.Align) {
        fill(color, alpha)
        paint.textSize = size
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textAlign = align
        canvas.drawText(value, cx, cy, paint)
    }

    private fun fill(color: Int, alpha: Float) {
        paint.color = color
        paint.alpha = (255 * alpha.coerceIn(0f, 1f)).toInt()
        paint.style = Paint.Style.FILL
    }

    private fun stroke(color: Int, width: Float, alpha: Float) {
        fill(color, alpha)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = width
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
    }

    private inner class Spring(k: Float, damping: Float, start: Float = 0f, step: Float = .001f, val axis: String? = null) {
        var value = start
            private set
        private var target = start
        private val holder = FloatValueHolder(start)
        val animation = SpringAnimation(holder).apply {
            spring = SpringForce(start).apply {
                stiffness = k
                dampingRatio = damping / (2f * sqrt(k))
            }
            minimumVisibleChange = step
            addUpdateListener { _, value, _ ->
                this@Spring.value = value
                invalidate()
            }
        }

        fun move(next: Float, immediate: Boolean = false, cause: String? = null) {
            if (target == next && !immediate) return
            target = next
            if (immediate || !motionAllowed()) snap()
            else {
                if (axis != null && cause != null && value != next) {
                    MuniaLog.i("Bubble position animation axis=$axis cause=$cause from_px=${value.roundToInt()} to_px=${next.roundToInt()}")
                }
                animation.animateToFinalPosition(next)
            }
        }

        fun snap() {
            animation.cancel()
            value = target
            holder.value = target
            invalidate()
        }

        fun cancel() = animation.cancel()
    }

    private companion object {
        const val SLATE = 0xff3b5b78.toInt()
        const val RED = 0xffd0201a.toInt()
        const val SOFT_BLUE = 0xff6f93b3.toInt()
        const val RING_BLUE = 0xff93abc1.toInt()
    }
}
