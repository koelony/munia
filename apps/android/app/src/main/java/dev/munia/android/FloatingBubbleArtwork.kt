package dev.munia.android

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Draws the bubble and its hints on a non-touchable surface. Input stays in two small windows. */
internal class FloatingBubbleArtwork(
    context: Context,
    private val screenCoordinates: Boolean = true,
    private val motionAllowed: () -> Boolean = ValueAnimator::areAnimatorsEnabled,
) : View(context) {
    private val painter = BubblePainter(context)
    private val density = resources.displayMetrics.density
    private val x = Spring(420f, 30f, step = .5f, axis = "x")
    private val y = Spring(420f, 30f, step = .5f)
    private val visible = Spring(380f, 22f)
    private val press = Spring(380f, 22f, 1f)
    private val dragX = Spring(520f, 28f, axis = "x")
    private val dragY = Spring(520f, 28f, axis = "y")
    private val reveal = Spring(360f, 30f)
    private val dim = Spring(250f, 28f, 1f)
    private val loudness = Spring(300f, 24f)
    private val unfold = Spring(420f, 20f)
    private val tuck = Spring(420f, 30f)
    private val channels = listOf(x, y, visible, press, dragX, dragY, reveal, dim, loudness, unfold, tuck)
    private var menu = false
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
        tuck.move(if (tucked) 1f else 0f, immediate)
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

    /** The wing springs out under the finger, and a little further while it carries the bubble. */
    fun holdWing(carrying: Boolean) = unfold.move(if (carrying) 1.6f else 1f)

    /** Keeps the actions around the bubble until the menu closes. */
    fun showMenu(open: Boolean, selection: BubbleAction? = null) {
        if (!open && !menu) return
        menu = open
        idleHints = true
        verticalHints = true
        picked = selection
        direction = BubbleGestureOutcome.NONE
        reveal.move(if (open) 1f else 0f)
        invalidate()
    }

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
        unfold.move(0f)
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
        painter.draw(canvas, BubbleDrawingFrame(
            x = x.value / density, y = y.value / density,
            offsetX = dragX.value / density, offsetY = dragY.value / density,
            scale = visible.value * press.value, size = size, shown = shown, dim = dim.value,
            reveal = reveal.value, level = loudness.value, phase = phase, motion = motionAllowed(),
            pose = pose, mode = mode, edge = edge, picked = picked, direction = direction,
            idleHints = idleHints, verticalHints = verticalHints, connectionAlert = connectionAlert,
            unfold = unfold.value, tuck = tuck.value, menu = menu,
        ))
        canvas.restore()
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
}
