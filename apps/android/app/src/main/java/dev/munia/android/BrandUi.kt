package dev.munia.android

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Switch
import kotlin.math.roundToInt

internal class Brand private constructor(night: Boolean) {
    val paper = shade("#F4F1EA", "#262625", night)
    val surface = shade("#FAF8F4", "#1E1E1D", night)
    val surface2 = shade("#EAE6DC", "#2E2E2C", night)
    val cardEdge = shade("#C7BEAF", "#55524D", night)
    val secondaryEdge = shade("#D7D0C3", "#474540", night)
    val line = shade("#D6D0C5", "#3A3936", night)
    val ink = shade("#2A2926", "#E6E2DA", night)
    val soft = shade("#625F59", "#A19D95", night)
    val slate = shade("#3B5B78", "#93ABC1", night)
    val slateDeep = shade("#2B455D", "#B3C7D9", night)
    val onSlate = shade("#FFFFFF", "#1E1E1D", night)
    val red = Color.parseColor("#D0201A")
    val redDeep = Color.parseColor("#B01B16")
    val warning = shade("#7A531B", "#E4BB7F", night)
    val redText = shade("#B01F1A", "#EC6C65", night)
    val success = shade("#2B654D", "#84C5A2", night)
    val white = Color.WHITE

    companion object {
        val light = Brand(false)
        val dark = Brand(true)

        private fun shade(light: String, dark: String, night: Boolean) =
            Color.parseColor(if (night) dark else light)
    }
}

internal val Context.brand: Brand
    get() = if (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
        Configuration.UI_MODE_NIGHT_YES) Brand.dark else Brand.light

/** Android's minimum touch target for every interactive control. */
internal const val MIN_TOUCH_DP = 48

internal fun Context.brandSwitch(copy: String) = Switch(this).apply {
    trackTintList = null
    trackDrawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_checked), rounded(brand.slate, 8).apply {
            setSize(dp(36), dp(16))
        })
        addState(intArrayOf(), rounded(brand.line, 8).apply { setSize(dp(36), dp(16)) })
    }
    splitTrack = false
    thumbTintList = ColorStateList.valueOf(brand.white)
    contentDescription = copy
    minimumWidth = dp(MIN_TOUCH_DP)
    minHeight = dp(MIN_TOUCH_DP)
}

internal fun Button.neutralDisabledStyle() {
    isEnabled = false
    setTextColor(context.brand.soft)
    background = context.rounded(context.brand.surface2, 12)
}

internal fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

internal fun Context.rounded(color: Int, radius: Int = 16, border: Int? = null) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = dp(radius).toFloat()
    if (border != null) setStroke(dp(1), border)
}

internal fun Context.column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
internal fun Context.row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }

internal fun Context.label(copy: String, size: Float, color: Int = brand.ink, strong: Boolean = false) =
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
    minimumHeight = dp(MIN_TOUCH_DP)
    minHeight = dp(MIN_TOUCH_DP)
    minWidth = 0
    minimumWidth = 0
    setPadding(dp(12), dp(4), dp(12), dp(4))
    background = RippleDrawable(ColorStateList.valueOf((ink and 0x00ffffff) or 0x22000000), rounded(fill, 12, border), null)
    setOnClickListener { onClick() }
}

/**
 * Chiron GoRound TC 700, the desktop `--font-display` for page titles and the wordmark. The Latin
 * subset comes from `apps/desktop/src/brand/fonts`; other scripts fall back to the system font.
 */
internal fun Context.displayLabel(copy: String, size: Float, color: Int = brand.ink) = label(copy, size, color).apply {
    typeface = resources.getFont(R.font.goround_bold)
    letterSpacing = -0.02f
}

/**
 * The desktop button roles: Koel Red fills the one main action on a surface (`.btn-accent`), a
 * A raised neutral fill carries secondary actions, and Harbour Slate marks selected segments.
 */
internal enum class Emphasis { PRIMARY, SECONDARY, SELECTED, SEGMENT }

internal fun Context.button(copy: String, emphasis: Emphasis, onClick: () -> Unit): Button {
    val colors = brand
    val (fill, ink) = when (emphasis) {
        Emphasis.PRIMARY -> colors.red to colors.white
        Emphasis.SECONDARY -> colors.surface2 to colors.ink
        Emphasis.SELECTED -> colors.slate to colors.onSlate
        Emphasis.SEGMENT -> Color.TRANSPARENT to colors.slate
    }
    return control(copy, fill, ink, onClick = onClick).apply {
        if (emphasis == Emphasis.SECONDARY) {
            background = RippleDrawable(
                ColorStateList.valueOf((ink and 0x00ffffff) or 0x22000000),
                raisedSurface(fill, brand.secondaryEdge, radius = 14),
                null,
            )
        }
        isSelected = emphasis == Emphasis.SELECTED
        if (emphasis == Emphasis.PRIMARY || emphasis == Emphasis.SELECTED) {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
    }
}

internal fun LinearLayout.gap(height: Int) {
    addView(View(context), LinearLayout.LayoutParams(1, context.dp(height)))
}

internal fun LinearLayout.weighted(view: View) {
    addView(view, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
}

internal fun Context.deviceRow(
    name: String,
    detail: String,
    icon: Int = R.drawable.ic_device_desktop,
    inUse: Boolean = false,
    connecting: Boolean = false,
    connectionFailed: Boolean = false,
    action: View? = null,
    onClick: (() -> Unit)? = null,
) = deviceRow(
    name,
    label(if (connecting) getString(R.string.connecting_detail, detail) else detail, 13f, brand.soft).apply {
        if (connectionFailed) {
            val prefix = "$detail · "
            text = SpannableString(prefix + getString(R.string.cannot_connect)).apply {
                setSpan(ForegroundColorSpan(brand.redText), prefix.length, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        if (connecting || connectionFailed) accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    },
    icon, inUse, action, onClick,
).apply {
    if (connectionFailed) stateDescription = getString(R.string.cannot_connect)
}

internal fun Context.deviceRow(
    name: String,
    detail: TextView,
    icon: Int = R.drawable.ic_device_desktop,
    inUse: Boolean = false,
    action: View? = null,
    onClick: (() -> Unit)? = null,
) = row().apply {
    minimumHeight = dp(MIN_TOUCH_DP)
    setPaddingRelative(dp(2), dp(9), dp(2), dp(9))
    if (onClick != null) {
        foreground = RippleDrawable(
            ColorStateList.valueOf((brand.ink and 0x00ffffff) or 0x22000000),
            null,
            rounded(Color.WHITE, 0),
        )
        isFocusable = true
        setOnClickListener { onClick() }
    }
    addView(ImageView(context).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(brand.soft)
        inaccessibleDecoration()
    }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(12) })
    weighted(column().apply {
        if (action != null) isScreenReaderFocusable = true
        addView(label(name, 15f, strong = true))
        gap(3)
        addView(detail)
    })
    if (action == null) isScreenReaderFocusable = true
    if (inUse) {
        stateDescription = getString(R.string.in_use)
        addView(View(context).apply {
            background = rounded(brand.success, 4)
            inaccessibleDecoration()
        }, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginStart = dp(12); marginEnd = dp(6) })
    }
    if (action != null) addView(action, LinearLayout.LayoutParams(-2, -2))
}

internal fun LinearLayout.deviceRowDivider() {
    addView(View(context).apply {
        setBackgroundColor(context.brand.line)
        inaccessibleDecoration()
    }, LinearLayout.LayoutParams(-1, 1))
}

internal fun View.inaccessibleDecoration() { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }

internal enum class CardArt(val image: Int, val gravity: Int, val width: Int, val height: Int, val opacity: Int) {
    SPRIG(R.drawable.card_sprig, Gravity.TOP or Gravity.END, 118, 76, 56),
    LEAVES(R.drawable.card_leaves, Gravity.BOTTOM or Gravity.START, 110, 62, 48),
    BRANCH(R.drawable.card_branch, Gravity.BOTTOM or Gravity.END, 136, 90, 52),
}

private fun Context.raisedSurface(
    fill: Int,
    edgeColor: Int,
    radius: Int,
    hairline: Int? = null,
    art: CardArt? = null,
): LayerDrawable {
    val edge = dp(2)
    val layers = mutableListOf<Drawable>(
        rounded(edgeColor, radius),
        rounded(fill, radius, hairline),
    )
    if (art != null) {
        layers += requireNotNull(getDrawable(art.image)).mutate().apply { alpha = art.opacity }
    }
    return LayerDrawable(layers.toTypedArray()).apply {
        setLayerInset(0, edge, edge, 0, 0)
        setLayerInset(1, 0, 0, edge, edge)
        if (art != null) {
            setLayerSize(2, dp(art.width), dp(art.height))
            setLayerGravity(2, art.gravity)
            val inset = dp(8)
            setLayerInset(2, inset, inset, inset + edge, inset + edge)
        }
    }
}

internal fun Context.brandCardBackground(radius: Int = 18, art: CardArt? = null) =
    raisedSurface(brand.surface, brand.cardEdge, radius, hairline = brand.cardEdge, art = art)

internal fun Context.brandCard(title: String? = null, art: CardArt? = null) = column().apply {
    setPadding(dp(15), dp(14), dp(15), dp(14))
    background = brandCardBackground(art = art)
    if (title != null) {
        addView(label(title, 19f, strong = true).apply { isAccessibilityHeading = true })
        gap(7)
    }
}

internal fun Context.brandEntry(placeholder: String, multiline: Boolean = false, initial: String = "") = EditText(this).apply {
    inputType = InputType.TYPE_CLASS_TEXT or
        if (multiline) InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        else InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
    hint = placeholder
    contentDescription = placeholder
    textSize = 15f
    minLines = if (multiline) 2 else 1
    maxLines = if (multiline) 4 else 2
    minHeight = dp(MIN_TOUCH_DP)
    setPadding(dp(12), dp(9), dp(12), dp(9))
    setTextColor(brand.ink)
    setHintTextColor(brand.soft)
    background = rounded(brand.paper, 12, brand.line)
    setText(initial)
}

internal fun Context.brandBack(parent: String, action: () -> Unit) = control(parent, Color.TRANSPARENT, brand.slate, onClick = action).apply {
    setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_back, 0, 0, 0)
    compoundDrawableTintList = ColorStateList.valueOf(brand.slate)
    compoundDrawablePadding = dp(6)
    setPaddingRelative(dp(6), 0, dp(14), 0)
    textSize = 15f
    contentDescription = getString(R.string.back_to, parent)
}


internal fun LinearLayout.brandPageHeading(title: String, subtitle: String?, titleSuffix: String? = null): TextView? {
    val subtitleView = subtitle?.let { context.label(it, 15f, context.brand.soft) }
    addView(context.column().apply {
        id = R.id.brand_page_heading
        addView(context.displayLabel(title, 30f).apply {
            isAccessibilityHeading = true
            if (titleSuffix != null) {
                text = SpannableString("$title · $titleSuffix").apply {
                    setSpan(ForegroundColorSpan(context.brand.soft), title.length, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(RelativeSizeSpan(.8f), title.length, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        })
        subtitleView?.let {
            addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(6) })
        }
        gap(17)
    })
    return subtitleView
}
