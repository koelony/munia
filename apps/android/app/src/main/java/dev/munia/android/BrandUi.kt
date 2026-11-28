package dev.munia.android

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

internal object Brand {
    val paper = Color.parseColor("#FAF8F4")
    val surface = Color.parseColor("#F4F1EA")
    val line = Color.parseColor("#D6D0C5")
    val ink = Color.parseColor("#2A2926")
    val soft = Color.parseColor("#625F59")
    val slate = Color.parseColor("#3B5B78")
    val slateSoft = Color.parseColor("#E9F0F6")
    val red = Color.parseColor("#D0201A")
    val redText = Color.parseColor("#B01F1A")
    val success = Color.parseColor("#2B654D")
    val white = Color.WHITE
}

internal fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

internal fun Context.rounded(color: Int, radius: Int = 16, border: Int? = null) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = dp(radius).toFloat()
    if (border != null) setStroke(dp(1), border)
}

internal fun Context.column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
internal fun Context.row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }

internal fun Context.label(copy: String, size: Float, color: Int = Brand.ink, strong: Boolean = false) =
    TextView(this).apply {
        text = copy
        textSize = size
        setTextColor(color)
        typeface = Typeface.create(if (strong) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
        includeFontPadding = false
    }

internal fun Context.control(
    copy: String,
    fill: Int,
    ink: Int,
    border: Int? = null,
    onClick: () -> Unit,
) = Button(this).apply {
    text = copy
    textSize = 14f
    isAllCaps = false
    stateListAnimator = null
    setTextColor(ink)
    minimumHeight = dp(46)
    minHeight = dp(46)
    minWidth = 0
    minimumWidth = 0
    setPadding(dp(12), dp(4), dp(12), dp(4))
    background = RippleDrawable(ColorStateList.valueOf(0x22000000), rounded(fill, 12, border), null)
    setOnClickListener { onClick() }
}

internal fun LinearLayout.gap(height: Int) {
    addView(View(context), LinearLayout.LayoutParams(1, context.dp(height)))
}

internal fun LinearLayout.weighted(view: View) {
    addView(view, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
}

internal fun View.inaccessibleDecoration() { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
