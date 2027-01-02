package dev.munia.android

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import kotlin.math.PI
import kotlin.math.cos

/** All geometry is in dp. The overlay samples its springs, while the guide samples its timeline. */
internal data class BubbleDrawingFrame(
    val x: Float = 0f,
    val y: Float = 0f,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
    val size: Float = 56f,
    val scale: Float = 1f,
    val shown: Float = 1f,
    val dim: Float = 1f,
    val reveal: Float = 0f,
    val level: Float = 0f,
    val phase: Float = 0f,
    val motion: Boolean = true,
    val pose: BubblePose = BubblePose.IDLE,
    val mode: VoiceMode = VoiceMode.DICTATE,
    val edge: BubbleEdge = BubbleEdge.RIGHT,
    val idleHints: Boolean = true,
    val verticalHints: Boolean = true,
    val picked: BubbleAction? = null,
    val direction: BubbleGestureOutcome = BubbleGestureOutcome.NONE,
    val connectionAlert: Boolean = false,
    /** 0 is half hidden behind the bubble, and 1 is stretched out. */
    val unfold: Float = 0f,
    /** 1 turns the wing up along the rim while the bubble is tucked. */
    val tuck: Float = 0f,
    /** The actions stay until one is picked, so each has its label and the bubble closes them. */
    val menu: Boolean = false,
)

internal class BubblePainter(private val context: Context) {
    private val colors = context.brand
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val oval = RectF()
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
    private val handle = Path().apply {
        moveTo(39f,48f); cubicTo(38f,29f,25f,11f,5f,5f); cubicTo(3.5f,11f,6f,16.5f,10.5f,19.5f)
        cubicTo(8.5f,20f,6.5f,19.8f,5f,19.5f); cubicTo(5f,25.5f,8.5f,30f,13.5f,32f)
        cubicTo(12f,32.7f,10.3f,32.8f,9f,32.7f); cubicTo(10f,39f,14f,44.5f,20f,48f); close()
    }
    private val handleFeathers = Path().apply {
        moveTo(33.5f,41f); cubicTo(31f,28.5f,23f,17.5f,10.5f,11.5f); cubicTo(11.5f,15.5f,14.5f,18f,18.5f,20f)
        cubicTo(16.5f,21f,14f,21.2f,12f,21f); cubicTo(14f,26f,17.5f,28.5f,22f,30f)
        cubicTo(20.5f,31.3f,18.5f,32f,16.5f,32f); cubicTo(19.5f,36.5f,25f,40f,33.5f,41f); close()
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

    fun draw(canvas: Canvas, frame: BubbleDrawingFrame) = with(frame) {
        val hint = reveal.coerceIn(0f, 1f)
        if (hint > .01f) drawHints(canvas, hint * shown)
        canvas.save()
        canvas.translate(x + offsetX, y + offsetY)
        val bodyScale = scale * size / 56f
        canvas.scale(bodyScale, bodyScale)
        drawBubble(canvas, shown * dim)
        canvas.restore()
    }

    private fun BubbleDrawingFrame.drawBubble(canvas: Canvas, opacity: Float) {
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
        if (pose == BubblePose.IDLE) drawHandle(canvas, opacity * (1f - reveal.coerceIn(0f, 1f)))
        if (rec) {
            val ring = if (blue) SOFT_BLUE else RED
            circle(canvas, 0f, 0f, 28f * (1.12f + this.level * .55f), ring, .20f * opacity)
        }
        if (done) {
            if (!motion) {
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
            val progress = if (motion) ((phase * 620f - 80f) / 300f).coerceIn(0f, 1f) else 1f
            drawnTick.reset()
            if (tick.getSegment(0f, tick.length * progress, drawnTick, true)) {
                stroke(Color.WHITE, 3f, opacity)
                canvas.drawPath(drawnTick, paint)
            }
        } else if (menu) {
            canvas.save()
            canvas.scale(1.25f, 1.25f)
            cancel.alpha = (255 * opacity).toInt()
            cancel.setTint(colors.ink)
            cancel.draw(canvas)
            canvas.restore()
        } else drawBird(canvas, rec, work, blue, opacity)
        if (pose == BubblePose.ERROR || connectionAlert) {
            // The inward corner stays visible when the bubble tucks into the edge.
            val cx = edge.outward * if (connectionAlert) -20f else 20f
            circle(canvas, cx, -20f, 8.5f, RED, opacity)
            text(canvas, "!", cx, -16.4f, 11f, Color.WHITE, opacity, Paint.Align.CENTER)
        }
    }

    /** The wing that moves the bubble and opens its menu. It is drawn for a bird on the left edge, then mirrored. */
    private fun BubbleDrawingFrame.drawHandle(canvas: Canvas, opacity: Float) {
        if (opacity <= .01f) return
        val folded = 1f - unfold
        canvas.save()
        canvas.scale(-edge.outward * 28f / 26f, 28f / 26f)
        canvas.rotate(BubbleWing.TUCK_TURN * tuck)
        canvas.translate(-10f + 3f * folded, -14f + 2f * folded)
        canvas.rotate(-8f * folded)
        canvas.scale(1f - .05f * folded, 1f - .05f * folded)
        canvas.rotate(-8f)
        canvas.scale(.62f, .62f)
        canvas.translate(-34f, -46f)
        paint.setShadowLayer(3f, 0f, 1.5f, (48 * opacity).toInt() shl 24)
        fill(colors.surface, opacity)
        canvas.drawPath(handle, paint)
        paint.clearShadowLayer()
        stroke(colors.cardEdge, 1.5f, opacity)
        canvas.drawPath(handle, paint)
        fill(if (colors == Brand.dark) 0xff9c9183.toInt() else 0xff655b4f.toInt(), opacity)
        canvas.drawPath(handleFeathers, paint)
        canvas.restore()
    }

    private fun BubbleDrawingFrame.drawBird(canvas: Canvas, recording: Boolean, working: Boolean, blue: Boolean, opacity: Float) {
        val motion = if (working && motion) (1f - cos((phase * 105f * 2 * PI).toFloat())) / 2f else 0f
        val level = if (recording) this.level else 0f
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

    private fun BubbleDrawingFrame.drawHints(canvas: Canvas, opacity: Float) {
        val cx = x
        val cy = y
        val distance = BubbleMenu.distance(size) * reveal
        if (verticalHints) {
            drawHint(canvas, cx, cy - distance, if (idleHints) translate else cancel,
                if (idleHints) BubbleAction.TRANSLATE else BubbleAction.CANCEL, opacity, BubbleGestureOutcome.UP)
            drawHint(canvas, cx, cy + distance, if (idleHints) mic else cancel,
                if (idleHints) BubbleAction.DICTATE else BubbleAction.CANCEL, opacity, BubbleGestureOutcome.DOWN)
        }
        if (idleHints) drawHint(canvas, cx - edge.outward * distance, cy, settings, BubbleAction.SETTINGS, opacity, direction)
    }

    private fun BubbleDrawingFrame.drawHint(
        canvas: Canvas, cx: Float, cy: Float, icon: Drawable, action: BubbleAction, opacity: Float, hintDirection: BubbleGestureOutcome,
    ) {
        val selected = picked == action && (action != BubbleAction.CANCEL || hintDirection == direction)
        val above = action == BubbleAction.SETTINGS
        val radius = 21f * (.82f + .18f * size / 56f) * (.5f + .5f * reveal) * if (selected) 1.14f else 1f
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
        if (!selected && !menu) return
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

    private companion object {
        const val SLATE = 0xff3b5b78.toInt()
        const val RED = 0xffd0201a.toInt()
        const val SOFT_BLUE = 0xff6f93b3.toInt()
        const val RING_BLUE = 0xff93abc1.toInt()
    }
}
