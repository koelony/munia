package dev.munia.android

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.view.View
import android.view.ViewGroup
import kotlin.math.roundToInt

internal const val KEY_RADIUS = 6

internal data class KeyCell(val left: Int, val right: Int, val insetLeft: Int, val insetRight: Int)

/** Each cell owns all space up to the next cell, including the visual gap and stagger edges. */
internal fun keyCells(width: Int, weights: List<Int>, stagger: Boolean = false): List<KeyCell> {
    val total = weights.sum() + if (stagger) 2 else 0
    var position = if (stagger) 1 else 0
    fun pixel(units: Int) = (units.toDouble() * width / total).roundToInt()
    return weights.mapIndexed { index, weight ->
        val faceLeft = pixel(position)
        position += weight
        val faceRight = pixel(position)
        val left = if (index == 0) 0 else faceLeft
        val right = if (index == weights.lastIndex) width else faceRight
        KeyCell(left, right, faceLeft - left, right - faceRight)
    }
}

@SuppressLint("ViewConstructor")
internal class TouchKeyRow(context: Context, private val pitch: Int, private val stagger: Boolean = false) :
    ViewGroup(context) {
    private val weights = mutableListOf<Int>()
    private var cells = emptyList<KeyCell>()

    init { isMotionEventSplittingEnabled = true }

    fun addKey(view: View, weight: Int = 2) {
        weights += weight
        addView(view)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = context.dp(pitch)
        cells = keyCells(width, weights, stagger)
        cells.forEachIndexed { index, cell ->
            getChildAt(index).measure(MeasureSpec.makeMeasureSpec(cell.right - cell.left, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
        }
        setMeasuredDimension(width, height)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        cells.forEachIndexed { index, cell ->
            val key = getChildAt(index)
            if ((cell.insetLeft != 0 || cell.insetRight != 0) && key.width != cell.right - cell.left) {
                key.typingFace(context.brand.paper, context.brand.ink, context.brand.line, cell.insetLeft, cell.insetRight)
            }
            key.layout(cell.left, 0, cell.right, bottom - top)
        }
    }
}

internal fun View.typingFace(fill: Int, ink: Int, border: Int? = null, leftExtra: Int = 0, rightExtra: Int = 0) {
    val face = context.rounded(fill, KEY_RADIUS, border)
    val ripple = RippleDrawable(ColorStateList.valueOf((ink and 0x00ffffff) or 0x22000000), face, null)
    val horizontal = context.dp(5)
    val left = horizontal / 2
    background = InsetDrawable(ripple, left + leftExtra, context.dp(4),
        horizontal - left + rightExtra, context.dp(4))
    setPadding(leftExtra + context.dp(2), 0, rightExtra + context.dp(2), 0)
}
