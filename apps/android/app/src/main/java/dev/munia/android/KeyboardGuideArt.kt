package dev.munia.android

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.LinearInterpolator
import kotlin.math.min

/**
 * The keyboard guide's looping illustration: a phone where a finger taps a text field, a keyboard
 * slides up, the keyboard switcher swaps it for Munia Keyboard, and the Dictate key pulses while
 * text arrives in the field. It draws with [Canvas] only, in the brand colours of the context.
 *
 * When the system turns animations off ("Remove animations", or an animator duration scale of 0),
 * it shows one static frame of the finished flow instead of looping.
 */
internal class KeyboardGuideArt(context: Context) : View(context) {
    private val colors = context.brand
    private val ease = AccelerateDecelerateInterpolator()
    private var progress = STATIC_FRAME
    var step = KeyboardGuideStep.ENABLE
        set(value) {
            if (field == value) return
            field = value
            animator.cancel()
            syncAnimation()
        }

    private fun frame(fraction: Float): Float = when (step) {
        KeyboardGuideStep.TAP -> fraction * SWITCH_AT
        KeyboardGuideStep.SWITCH -> SWITCH_AT + fraction * (DICTATE_AT - SWITCH_AT)
        KeyboardGuideStep.SPEAK -> DICTATE_AT + fraction * (0.93f - DICTATE_AT)
        KeyboardGuideStep.FINISHED -> STATIC_FRAME
        KeyboardGuideStep.ENABLE -> fraction
    }

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = CYCLE_MS
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            progress = frame(it.animatedValue as Float)
            invalidate()
        }
    }
    private val scaleListener = ValueAnimator.DurationScaleChangeListener { post(::syncAnimation) }
    private var shown = false

    /** True while the loop runs; false when it shows the static frame. */
    val animating: Boolean get() = animator.isStarted

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
    }
    private val phone = RectF()
    private val screen = RectF()
    private val field = RectF()
    private val keyboard = RectF()
    private val switcher = RectF()
    private val translateKey = RectF()
    private val dictateKey = RectF()
    private val scratch = RectF()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = "Animation: tap the practice field, switch to Munia Keyboard with the " +
            "keyboard button, then tap Dictate and speak."
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(getDefaultSize(suggestedMinimumWidth, widthMeasureSpec),
            resolveSize(context.dp(196), heightMeasureSpec))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ValueAnimator.registerDurationScaleChangeListener(scaleListener)
        syncAnimation()
    }

    override fun onDetachedFromWindow() {
        ValueAnimator.unregisterDurationScaleChangeListener(scaleListener)
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        shown = isVisible
        syncAnimation()
    }

    private fun syncAnimation() {
        val run = shown && isAttachedToWindow && ValueAnimator.areAnimatorsEnabled()
        if (run && step != KeyboardGuideStep.FINISHED) {
            animator.duration = if (step == KeyboardGuideStep.ENABLE) CYCLE_MS else 2400L
            if (!animator.isStarted) animator.start()
            return
        }
        animator.cancel()
        progress = frame(STATIC_FRAME)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val t = progress
        val scale = min(1f, height / dp(196f))
        if (scale <= 0f) return
        canvas.save()
        canvas.scale(scale, scale, width / 2f, 0f)
        layoutPhone(height / scale)
        // The whole picture fades out at the end of each loop, so the restart isn't a jump.
        val fade = 1f - span(t, 0.93f, 1f)
        val layer = if (fade < 1f) canvas.saveLayerAlpha(null, (fade * 255).toInt()) else -1

        fill.color = colors.paper
        canvas.drawRoundRect(phone, dp(18f), dp(18f), fill)
        stroke.color = colors.line
        stroke.strokeWidth = dp(2f)
        canvas.drawRoundRect(phone, dp(18f), dp(18f), stroke)

        canvas.save()
        canvas.clipRect(screen)
        drawApp(canvas, t)
        drawKeyboard(canvas, t)
        canvas.restore()
        // The speaker slot.
        fill.color = colors.line
        scratch.set(phone.centerX() - dp(12f), phone.top + dp(5f), phone.centerX() + dp(12f), phone.top + dp(8f))
        canvas.drawRoundRect(scratch, dp(2f), dp(2f), fill)
        drawFinger(canvas, t)
        if (layer >= 0) canvas.restoreToCount(layer)
        canvas.restore()
    }

    private fun layoutPhone(canvasHeight: Float) {
        val height = canvasHeight - dp(8f)
        val width = min(height * 0.62f, this.width - dp(8f))
        val left = (this.width - width) / 2f
        phone.set(left, dp(4f), left + width, dp(4f) + height)
        screen.set(phone.left + dp(6f), phone.top + dp(14f), phone.right - dp(6f), phone.bottom - dp(8f))
        field.set(screen.left + dp(8f), screen.top + dp(22f), screen.right - dp(8f), screen.top + dp(60f))
        val keyboardHeight = screen.height() * 0.50f
        keyboard.set(screen.left, screen.bottom - keyboardHeight, screen.right, screen.bottom)
        // The navigation bar's keyboard switcher, bottom right, below the keys.
        val navTop = keyboard.bottom - dp(16f)
        switcher.set(keyboard.right - dp(24f), navTop + dp(3f), keyboard.right - dp(8f), navTop + dp(13f))
        val keyTop = navTop - dp(34f)
        val gap = dp(5f)
        val half = (keyboard.width() - gap * 3) / 2
        translateKey.set(keyboard.left + gap, keyTop, keyboard.left + gap + half, keyTop + dp(28f))
        dictateKey.set(translateKey.right + gap, keyTop, keyboard.right - gap, keyTop + dp(28f))
    }

    private fun drawApp(canvas: Canvas, t: Float) {
        fill.color = colors.surface2
        scratch.set(screen.left + dp(8f), screen.top + dp(8f), screen.left + screen.width() * 0.45f, screen.top + dp(13f))
        canvas.drawRoundRect(scratch, dp(3f), dp(3f), fill)

        val focused = t >= TAP_FIELD_AT
        fill.color = colors.surface
        canvas.drawRoundRect(field, dp(8f), dp(8f), fill)
        stroke.color = if (focused) colors.slate else colors.line
        stroke.strokeWidth = dp(if (focused) 2f else 1f)
        canvas.drawRoundRect(field, dp(8f), dp(8f), stroke)

        // Text arrives while the Dictate key pulses: two lines that grow from the left.
        val typed = span(t, 0.70f, 0.88f)
        val lineHeight = dp(5f)
        val first = field.width() - dp(20f)
        var cursorX = field.left + dp(10f)
        var cursorY = field.top + dp(10f)
        if (typed > 0f) {
            fill.color = colors.ink
            val firstWidth = first * min(1f, typed * 1.6f)
            scratch.set(field.left + dp(10f), field.top + dp(10f), field.left + dp(10f) + firstWidth, field.top + dp(10f) + lineHeight)
            canvas.drawRoundRect(scratch, lineHeight / 2, lineHeight / 2, fill)
            cursorX = scratch.right + dp(3f)
            if (typed > 0.625f) {
                val secondWidth = first * 0.55f * ((typed - 0.625f) / 0.375f)
                cursorY = field.top + dp(22f)
                scratch.set(field.left + dp(10f), cursorY, field.left + dp(10f) + secondWidth, cursorY + lineHeight)
                canvas.drawRoundRect(scratch, lineHeight / 2, lineHeight / 2, fill)
                cursorX = scratch.right + dp(3f)
            }
        }
        val blink = !animating || (t * CYCLE_MS / 500).toInt() % 2 == 0
        if (focused && blink) {
            fill.color = colors.slate
            scratch.set(cursorX, cursorY - dp(2f), cursorX + dp(1.5f), cursorY + dp(9f))
            canvas.drawRect(scratch, fill)
        }
    }

    private fun drawKeyboard(canvas: Canvas, t: Float) {
        val rise = ease.getInterpolation(span(t, 0.20f, 0.30f))
        if (rise <= 0f) return
        canvas.save()
        canvas.translate(0f, keyboard.height() * (1f - rise))
        fill.color = colors.surface2
        canvas.drawRect(keyboard, fill)

        // Another keyboard first, then Munia Keyboard after the switcher is tapped.
        val munia = span(t, SWITCH_AT + 0.05f, SWITCH_AT + 0.12f)
        if (munia < 1f) {
            val layer = canvas.saveLayerAlpha(keyboard, ((1f - munia) * 255).toInt())
            drawLetterKeys(canvas)
            canvas.restoreToCount(layer)
        }
        if (munia > 0f) {
            val layer = canvas.saveLayerAlpha(keyboard, (munia * 255).toInt())
            drawMuniaKeys(canvas, t)
            canvas.restoreToCount(layer)
        }

        // Navigation bar with the keyboard switcher.
        stroke.color = colors.soft
        stroke.strokeWidth = dp(1.2f)
        canvas.drawRoundRect(switcher, dp(2f), dp(2f), stroke)
        fill.color = colors.soft
        for (index in 0 until 3) {
            val x = switcher.left + dp(4f) + index * dp(4f)
            canvas.drawCircle(x, switcher.centerY() - dp(1.5f), dp(0.9f), fill)
        }
        scratch.set(switcher.left + dp(4f), switcher.centerY() + dp(1.5f), switcher.right - dp(4f), switcher.centerY() + dp(2.7f))
        canvas.drawRect(scratch, fill)
        scratch.set(keyboard.centerX() - dp(14f), switcher.centerY() - dp(1f), keyboard.centerX() + dp(14f), switcher.centerY() + dp(1f))
        canvas.drawRoundRect(scratch, dp(1f), dp(1f), fill)
        canvas.restore()
    }

    private fun drawLetterKeys(canvas: Canvas) {
        fill.color = colors.paper
        val rows = intArrayOf(8, 7, 6)
        val top = keyboard.top + dp(10f)
        val gap = dp(3f)
        val keyHeight = dp(13f)
        rows.forEachIndexed { row, count ->
            val keyWidth = (keyboard.width() - gap * 9) / 8
            val offset = (keyboard.width() - count * keyWidth - (count - 1) * gap) / 2
            for (index in 0 until count) {
                val left = keyboard.left + offset + index * (keyWidth + gap)
                val y = top + row * (keyHeight + gap)
                scratch.set(left, y, left + keyWidth, y + keyHeight)
                canvas.drawRoundRect(scratch, dp(2f), dp(2f), fill)
            }
        }
        val y = top + 3 * (keyHeight + gap)
        scratch.set(keyboard.left + keyboard.width() * 0.25f, y, keyboard.right - keyboard.width() * 0.25f, y + keyHeight)
        canvas.drawRoundRect(scratch, dp(2f), dp(2f), fill)
    }

    private fun drawMuniaKeys(canvas: Canvas, t: Float) {
        // Header: the Munia mark and wordmark, then a hint line.
        fill.color = colors.red
        canvas.drawCircle(keyboard.left + dp(11f), keyboard.top + dp(12f), dp(4f), fill)
        text.textAlign = Paint.Align.LEFT
        text.textSize = dp(8f)
        text.color = colors.ink
        canvas.drawText("Munia", keyboard.left + dp(18f), keyboard.top + dp(15f), text)
        fill.color = colors.line
        scratch.set(keyboard.left + dp(7f), keyboard.top + dp(24f), keyboard.right - dp(20f), keyboard.top + dp(28f))
        canvas.drawRoundRect(scratch, dp(2f), dp(2f), fill)

        // The Dictate key pulses from the tap onwards.
        val pressed = span(t, DICTATE_AT + 0.06f, DICTATE_AT + 0.08f)
        if (pressed > 0f) {
            val beat = if (animating) ((t - DICTATE_AT - 0.06f) / 0.11f) % 1f else 0.45f
            val grow = dp(7f) * beat
            stroke.color = colors.red
            stroke.strokeWidth = dp(2f)
            stroke.alpha = ((1f - beat) * 200).toInt()
            scratch.set(dictateKey.left - grow, dictateKey.top - grow, dictateKey.right + grow, dictateKey.bottom + grow)
            canvas.drawRoundRect(scratch, dp(7f) + grow, dp(7f) + grow, stroke)
            stroke.alpha = 255
        }
        fill.color = colors.surface
        canvas.drawRoundRect(translateKey, dp(7f), dp(7f), fill)
        fill.color = if (pressed > 0f) colors.redDeep else colors.red
        canvas.drawRoundRect(dictateKey, dp(7f), dp(7f), fill)
        text.textAlign = Paint.Align.CENTER
        text.textSize = dp(8.5f)
        val baseline = translateKey.centerY() + dp(3f)
        text.color = colors.ink
        canvas.drawText("Translate", translateKey.centerX(), baseline, text)
        text.color = colors.white
        canvas.drawText("Dictate", dictateKey.centerX(), baseline, text)
    }

    /** A fingertip that moves between targets and dips when it taps. */
    private fun drawFinger(canvas: Canvas, t: Float) {
        val rise = ease.getInterpolation(span(t, 0.20f, 0.30f))
        val lift = keyboard.height() * (1f - rise)
        val rest = floatArrayOf(phone.right + dp(14f), phone.bottom - dp(10f))
        val stops = listOf(
            Stop(0.00f, rest[0], rest[1]),
            Stop(0.06f, rest[0], rest[1]),
            Stop(TAP_FIELD_AT, field.centerX() + dp(10f), field.centerY()),
            Stop(0.24f, field.centerX() + dp(10f), field.centerY()),
            Stop(SWITCH_AT, switcher.centerX(), switcher.centerY() + lift),
            Stop(SWITCH_AT + 0.08f, switcher.centerX(), switcher.centerY() + lift),
            Stop(DICTATE_AT + 0.06f, dictateKey.centerX(), dictateKey.centerY()),
            Stop(1.00f, dictateKey.centerX(), dictateKey.centerY()),
        )
        val next = stops.indexOfFirst { it.at >= t }.coerceAtLeast(1)
        val from = stops[next - 1]
        val to = stops[next]
        val k = ease.getInterpolation(if (to.at == from.at) 1f else ((t - from.at) / (to.at - from.at)).coerceIn(0f, 1f))
        val x = from.x + (to.x - from.x) * k
        val y = from.y + (to.y - from.y) * k

        // A ring opens at each tap.
        for (tap in floatArrayOf(TAP_FIELD_AT, SWITCH_AT, DICTATE_AT + 0.06f)) {
            val ring = span(t, tap, tap + 0.06f)
            if (ring <= 0f || ring >= 1f) continue
            stroke.color = colors.slate
            stroke.strokeWidth = dp(1.5f)
            stroke.alpha = ((1f - ring) * 220).toInt()
            canvas.drawCircle(x, y, dp(6f) + dp(12f) * ring, stroke)
            stroke.alpha = 255
        }
        drawGuideFinger(canvas, x, y, dp(10f), colors.ink, fill, stroke)
    }

    private class Stop(val at: Float, val x: Float, val y: Float)

    private fun span(t: Float, start: Float, end: Float) = ((t - start) / (end - start)).coerceIn(0f, 1f)

    private fun dp(value: Float) = value * resources.displayMetrics.density

    companion object {
        const val CYCLE_MS = 7_000L
        private const val TAP_FIELD_AT = 0.14f
        private const val SWITCH_AT = 0.40f
        private const val DICTATE_AT = 0.56f
        /** The frame shown without animations: Munia Keyboard up, Dictate tapped, text arriving. */
        const val STATIC_FRAME = 0.80f
    }
}


internal fun drawGuideFinger(canvas: Canvas, x: Float, y: Float, radius: Float, ink: Int, fill: Paint, stroke: Paint) {
    fill.color = ink
    fill.alpha = 70
    canvas.drawCircle(x, y, radius, fill)
    fill.alpha = 255
    stroke.color = ink
    stroke.strokeWidth = radius * .15f
    stroke.alpha = 150
    canvas.drawCircle(x, y, radius, stroke)
    stroke.alpha = 255
}
