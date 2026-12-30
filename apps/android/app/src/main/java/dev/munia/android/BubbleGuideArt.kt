package dev.munia.android

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** Each pose, including the bird's wing and working arc, is sampled from the same clock. */
internal class BubbleGuideArt(context: Context, private val step: OnboardingStep) : View(context) {
    private val colors = context.brand
    private val painter = BubblePainter(context)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    internal val cycle = when (step) {
        OnboardingStep.HOLD -> 11_000L
        OnboardingStep.TALK, OnboardingStep.MOVE -> 5000L
        else -> 6500L
    }
    private val staticFrame = when (step) {
        OnboardingStep.TALK -> .575f
        OnboardingStep.HOLD -> .26f
        OnboardingStep.GESTURES -> .51f
        OnboardingStep.MOVE -> .65f
        OnboardingStep.TROUBLE -> .623f
        else -> error("No bubble guide for $step")
    }
    internal var progress = staticFrame
        private set
    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = cycle
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            progress = it.animatedValue as Float
            invalidate()
        }
    }
    private val scaleListener = ValueAnimator.DurationScaleChangeListener { post(::syncAnimation) }
    private var shown = false

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = when (step) {
            OnboardingStep.TALK -> context.getString(R.string.guide_art_talk)
            OnboardingStep.HOLD -> context.getString(R.string.hold_to_talk_guide_description)
            OnboardingStep.GESTURES -> context.getString(R.string.guide_art_gestures)
            OnboardingStep.MOVE -> context.getString(R.string.guide_art_move)
            else -> context.getString(R.string.guide_art_trouble)
        }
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
        if (shown && isAttachedToWindow && ValueAnimator.areAnimatorsEnabled()) {
            if (!animator.isStarted) animator.start()
        } else {
            animator.cancel()
            progress = staticFrame
            invalidate()
        }
    }

    // Coordinates in the illustration's 200 × 180 drawing space, independent of device density.
    private data class Scene(
        val bubble: BubbleDrawingFrame,
        val press: GuidePress,
        val contactX: Float = DOCK_X, val contactY: Float = DOCK_Y,
        val x: Float = DOCK_X, val y: Float = DOCK_Y,
        val fingerX: Float = REST_X, val fingerY: Float = REST_Y,
        val hold: HoldText? = null,
        val typed: Float = 0f, val sheet: Float = 0f, val card: Float = 0f,
    )

    override fun onDraw(canvas: Canvas) = drawFrame(canvas, progress)

    internal fun drawFrame(canvas: Canvas, t: Float) {
        val scale = min(width / 200f, height / 180f)
        if (scale <= 0f) return
        val scene = when (step) {
            OnboardingStep.TALK -> talk(t)
            OnboardingStep.HOLD -> hold(t)
            OnboardingStep.GESTURES -> gestures(t)
            OnboardingStep.MOVE -> move(t)
            else -> trouble(t)
        }
        canvas.save()
        canvas.translate((width - 200f * scale) / 2, (height - 180f * scale) / 2)
        canvas.scale(scale, scale)
        val alpha = 1f - ease(t, .94f, 1f)
        if (alpha < 1f) canvas.saveLayerAlpha(0f, 0f, 200f, 180f, (255 * alpha).toInt())
        drawPhone(canvas, scene, t)
        canvas.save()
        canvas.translate(scene.x, scene.y)
        canvas.scale(BUBBLE_SCALE, BUBBLE_SCALE)
        painter.draw(canvas, scene.bubble)
        canvas.restore()
        if (scene.card > 0f) drawCard(canvas, scene.card)
        drawGuideFinger(canvas, scene.fingerX, scene.fingerY, 8f, colors, fill, stroke,
            scene.press, scene.contactX, scene.contactY)
        if (alpha < 1f) canvas.restore()
        canvas.restore()
    }

    private fun talk(t: Float): Scene {
        val touch = beat(t, .04f, .15f, .20f, .29f) + beat(t, .47f, .56f, .59f, .67f)
        val press = beat(t, .14f, .17f, .18f, .21f) + beat(t, .54f, .57f, .58f, .61f)
        val pose = when {
            t < .18f -> BubblePose.IDLE
            t < .58f -> BubblePose.RECORDING
            t < .74f -> BubblePose.WORKING
            t < .89f -> BubblePose.DONE
            else -> BubblePose.IDLE
        }
        val phase = if (pose == BubblePose.WORKING) (t - .58f) * cycle / 71400f
            else ((t - .74f) * cycle / 620f).coerceIn(0f, 1f)
        return Scene(BubbleDrawingFrame(pose = pose, scale = 1f - .07f * press,
            phase = phase, level = pulse(t)),
            press = if (t < .56f) press(t, .15f, .19f) else press(t, .56f, .59f),
            fingerX = mix(REST_X, DOCK_X, touch),
            fingerY = mix(REST_Y, DOCK_Y, touch), typed = ease(t, .75f, .91f))
    }

    private data class HoldText(
        val firstLine: String,
        val secondLine: String,
        val draft: String,
        val seconds: Int,
        val cancelled: Boolean,
    )

    // The first hold settles during a phrase pause. Moving away late in a second
    // hold removes only that draft, leaving the first sentence and the bubble in place.
    private fun hold(t: Float): Scene {
        val ms = t * cycle
        val pause = 2900f
        val settled = pause + HOLD_PAUSE_MS
        val done = 5700f
        val nextTouch = 7250f
        val second = ms >= done + BUBBLE_COMPLETION_MS
        val down = if (second) nextTouch else 600f
        val up = if (second) 10000f else 5450f
        val start = down + BUBBLE_HOLD_MS
        val reach = beat(ms, down - 450f, down, up, up + 450f)
        val drag = 86f * ease(ms, nextTouch + BUBBLE_TALK_STAY_MS, 9800f)
        val cancelled = drag > BUBBLE_TALK_CANCEL_DP
        val pose = when {
            ms < start || cancelled -> BubblePose.IDLE
            ms < up -> BubblePose.RECORDING
            ms < done -> BubblePose.WORKING
            else -> BubblePose.DONE
        }
        val phase = if (pose == BubblePose.WORKING) (ms - up) / 71400f
            else ((ms - done) / 620f).coerceIn(0f, 1f)
        val level = if (ms in pause..nextTouch) 0f else pulse(t * 2f)
        val lean = bubbleResistedOffset(0f, min(drag, BUBBLE_TALK_CANCEL_DP.toFloat()),
            density = 1f, edge = BubbleEdge.RIGHT, idle = false)
        val first = when {
            ms < 1700f -> ""
            ms < 2250f -> context.getString(R.string.guide_hold_start)
            ms < 2800f -> context.getString(R.string.guide_hold_more)
            ms < settled -> context.getString(R.string.guide_hold_draft)
            else -> context.getString(R.string.guide_hold_settled)
        }
        val extra = if (ms >= 8450f && !cancelled) context.getString(R.string.guide_hold_extra) else ""
        val draft = if (ms < settled) first else extra
        return Scene(
            BubbleDrawingFrame(pose = pose, phase = phase, level = level,
                scale = 1f - .07f * beat(ms, down, down + 80f, start, start + 120f),
                offsetY = lean.y * (1f - ease(ms, 9550f, 9750f))),
            press = press(t, down / cycle, up / cycle),
            fingerX = mix(REST_X, DOCK_X, reach),
            fingerY = mix(REST_Y, DOCK_Y + drag * BUBBLE_SCALE, reach),
            hold = HoldText(first, extra, draft, ((ms - start) / 1000f).toInt(), cancelled),
        )
    }

    private fun gestures(t: Float): Scene {
        val part = min(2, (t * 3).toInt())
        val local = t * 3 - part
        val reach = beat(local, .01f, .19f, .62f, .82f)
        val drag = beat(local, .24f, .48f, .60f, .72f)
        val reveal = beat(local, .21f, .38f, .60f, .70f)
        val action = when (part) {
            0 -> BubbleAction.DICTATE
            1 -> BubbleAction.TRANSLATE
            else -> BubbleAction.SETTINGS
        }
        val dx = if (part == 2) -26f * drag else 0f
        val dy = when (part) { 0 -> 26f * drag; 1 -> -26f * drag; else -> 0f }
        val recording = part < 2 && local in 0.63f..0.94f
        return Scene(BubbleDrawingFrame(
            offsetX = dx, offsetY = dy, reveal = reveal,
            picked = action.takeIf { local in 0.42f..0.64f },
            pose = if (recording) BubblePose.RECORDING else BubblePose.IDLE,
            mode = if (part == 1) VoiceMode.TRANSLATE else VoiceMode.DICTATE, level = pulse(t),
        ), press = GuidePress(local, .19f, .60f, cycle / 3f),
            fingerX = mix(REST_X, DOCK_X + dx * BUBBLE_SCALE, reach),
            fingerY = mix(REST_Y, DOCK_Y + dy * BUBBLE_SCALE, reach),
            sheet = if (part == 2) beat(local, .61f, .73f, .83f, .96f) else 0f)
    }

    private fun move(t: Float): Scene {
        val reach = beat(t, .04f, .16f, .76f, .89f)
        val lift = beat(t, .22f, .31f, .73f, .79f)
        val x = mix(DOCK_X, 51f, ease(t, .48f, .73f))
        val y = mix(DOCK_Y, 57f, ease(t, .32f, .47f))
        return Scene(BubbleDrawingFrame(scale = 1f + .14f * lift,
            edge = if (t >= .72f) BubbleEdge.LEFT else BubbleEdge.RIGHT), press(t, .16f, .74f), x = x, y = y,
            fingerX = mix(REST_X, x, reach), fingerY = mix(REST_Y, y, reach))
    }

    private fun trouble(t: Float): Scene {
        val swipe = beat(t, .06f, .13f, .25f, .35f)
        val drag = beat(t, .14f, .23f, .25f, .32f)
        val dismiss = beat(t, .51f, .61f, .64f, .73f)
        val reopen = beat(t, .74f, .83f, .85f, .92f)
        val card = beat(t, .39f, .46f, .62f, .68f) + ease(t, .85f, .91f)
        val pose = when {
            t < .25f -> BubblePose.RECORDING
            t in 0.39f..0.62f -> BubblePose.ERROR
            else -> BubblePose.IDLE
        }
        return Scene(BubbleDrawingFrame(pose = pose, connectionAlert = t >= .62f, level = pulse(t),
            reveal = drag, idleHints = false, offsetY = 26f * drag,
            picked = BubbleAction.CANCEL.takeIf { t in 0.20f..0.25f }, direction = BubbleGestureOutcome.DOWN),
            press = when {
                t >= .83f -> press(t, .83f, .85f)
                t >= .61f -> press(t, .61f, .64f)
                else -> press(t, .13f, .25f)
            },
            contactX = if (t in 0.61f..0.82f) 84f else DOCK_X,
            contactY = if (t in 0.61f..0.82f) 123f else DOCK_Y,
            fingerX = mix(mix(REST_X, DOCK_X, swipe + reopen), 84f, dismiss),
            fingerY = mix(mix(REST_Y, DOCK_Y + 26f * drag * BUBBLE_SCALE, swipe + reopen), 123f, dismiss),
            card = card)
    }

    private fun drawPhone(canvas: Canvas, scene: Scene, t: Float) {
        fun box(l: Float, top: Float, r: Float, b: Float, radius: Float, color: Int) {
            fill.color = color
            canvas.drawRoundRect(l, top, r, b, radius, radius, fill)
        }
        box(29f, 3f, 171f, 177f, 17f, colors.cardEdge)
        box(31f, 5f, 169f, 175f, 15f, colors.paper)
        box(90f, 9f, 110f, 12f, 2f, colors.cardEdge)
        box(42f, 25f, 83f, 30f, 3f, colors.line)
        box(42f, 39f, 158f, 77f, 7f, colors.cardEdge)
        box(43f, 40f, 157f, 76f, 6f, colors.surface)
        if (scene.hold != null) {
            drawHold(canvas, scene.hold, scene.bubble)
        } else if (scene.typed > 0f) {
            box(51f, 49f, 51f + 88f * min(1f, scene.typed * 1.6f), 53f, 2f, colors.soft)
            val second = ((scene.typed - .625f) / .375f).coerceIn(0f, 1f)
            if (second > 0) box(51f, 60f, 51f + 52f * second, 64f, 2f, colors.soft)
        } else if (scene.bubble.pose == BubblePose.RECORDING) {
            for (i in 0..6) {
                val half = 2f + 6f * pulse(t + i * .017f)
                val x = 52f + i * 5f
                box(x, 58f - half, x + 2.8f, 58f + half, 1.4f, colors.soft)
            }
        } else box(51f, 50f, 52.6f, 64f, 1f, colors.slate)
        if (scene.sheet > 0f) {
            canvas.save()
            canvas.clipRect(35f, 18f, 165f, 164f)
            canvas.translate(0f, 43f * (1f - scene.sheet))
            box(36f, 121f, 164f, 174f, 8f, colors.cardEdge)
            box(37f, 122f, 163f, 174f, 7f, colors.surface)
            box(90f, 126f, 110f, 128f, 1f, colors.line)
            write(canvas, context.getString(R.string.guide_art_settings), 100f, 146f, 10f, colors.ink)
            canvas.restore()
        }
        box(85f, 167f, 115f, 169f, 1f, colors.cardEdge)
    }

    private fun drawHold(canvas: Canvas, text: HoldText, bubble: BubbleDrawingFrame) {
        // The field gets plain text. Only the card underlines words that can change.
        label.textAlign = Paint.Align.LEFT
        write(canvas, text.firstLine, 50f, 54f, 12f, colors.ink)
        write(canvas, text.secondLine, 50f, 69f, 12f, colors.ink)
        val second = text.secondLine.isNotEmpty()
        val x = 51f + label.measureText(if (second) text.secondLine else text.firstLine)
        val y = if (second) 59f else 44f
        fill.color = colors.slate
        canvas.drawRoundRect(x, y, x + 1.4f, y + 12f, 1f, 1f, fill)
        label.textAlign = Paint.Align.CENTER
        if (!text.cancelled && bubble.pose != BubblePose.RECORDING) return

        val half = if (text.cancelled) 13f else 20f
        fill.color = colors.cardEdge
        canvas.drawRoundRect(39f, DOCK_Y - half, 129f, DOCK_Y + half + 1f, 7f, 7f, fill)
        fill.color = colors.surface
        canvas.drawRoundRect(40f, DOCK_Y - half + 1f, 128f, DOCK_Y + half - 1f, 6f, 6f, fill)
        if (text.cancelled) {
            write(canvas, context.getString(R.string.hold_to_talk_cancelled), 84f, 108f, 12f, colors.ink)
            return
        }
        write(canvas, clock(text.seconds), 63f, 100f, 11f, colors.slate)
        fill.color = colors.red
        for (i in 0..6) {
            val h = 1.5f + (6 - i * 2 % 5) * bubble.level
            val left = 85f + i * 5f
            canvas.drawRoundRect(left, 96f - h, left + 3f, 96f + h, 1.5f, 1.5f, fill)
        }
        label.isUnderlineText = true
        write(canvas, text.draft, 84f, 116f, 11.5f, colors.ink)
        label.isUnderlineText = false
    }

    private fun drawCard(canvas: Canvas, open: Float) {
        canvas.saveLayerAlpha(35f, 66f, 132f, 145f, (255 * open).toInt())
        canvas.translate(5f * (1f - open), 0f)
        fun row(top: Float, bottom: Float, radius: Float, color: Int, left: Float = 48f, right: Float = 120f) {
            fill.color = color
            canvas.drawRoundRect(left, top, right, bottom, radius, radius, fill)
        }
        row(69f, 135f, 7f, colors.cardEdge, 41f, 127f)
        row(70f, 133f, 6f, colors.surface, 42f, 126f)
        row(76f, 92f, 4f, colors.surface2)
        write(canvas, context.getString(R.string.guide_art_copy), 84f, 87.5f, 10f, colors.ink)
        row(96f, 112f, 4f, colors.red)
        write(canvas, context.getString(R.string.relay_retry), 84f, 107.5f, 10f, colors.white)
        write(canvas, context.getString(R.string.floating_bubble_dismiss), 84f, 126f, 10f, colors.slate)
        canvas.restore()
    }

    private fun write(canvas: Canvas, value: String, x: Float, baseline: Float, size: Float, color: Int) {
        label.color = color
        label.textSize = size
        canvas.drawText(value, x, baseline, label)
    }

    private fun ease(t: Float, start: Float, end: Float): Float {
        val fraction = ((t - start) / (end - start)).coerceIn(0f, 1f)
        return ((1.0 - cos(PI * fraction)) / 2.0).toFloat()
    }

    private fun press(t: Float, down: Float, up: Float) = GuidePress(t, down, up, cycle.toFloat())

    private fun beat(t: Float, start: Float, arrive: Float, leave: Float, end: Float) =
        ease(t, start, arrive) - ease(t, leave, end)

    private fun mix(a: Float, b: Float, k: Float) = a + (b - a) * k
    private fun pulse(t: Float) = .48f + .36f * sin(51f * t) + .15f * sin(87f * t)

    private companion object {
        const val DOCK_X = 149f
        const val DOCK_Y = 104f
        const val REST_X = 179f
        const val REST_Y = 147f
        const val BUBBLE_SCALE = .53f
    }
}
