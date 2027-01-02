package dev.munia.android

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.RippleDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** Home action card for the floating bubble in Cloud-enabled builds. */
internal class HomeActions(
    private val context: Context,
    onFloatingBubbleClick: () -> Unit,
    onCompleteGuide: () -> Unit = {},
    onHoldGuide: () -> Unit = {},
    holdGuideIsNew: Boolean = false,
) {
    private val colors = context.brand
    private val night = colors == Brand.dark
    private val activePillFill = (colors.success and 0x00ffffff) or (if (night) 0x29000000 else 0x1F000000)
    private val activePillBorder = (colors.success and 0x00ffffff) or (if (night) 0x57000000 else 0x47000000)

    private var bubbleRow: LinearLayout? = null
    private var bubbleIconWell: FrameLayout? = null
    private var bubbleIcon: ImageView? = null
    private var bubbleTitle: TextView? = null
    private var bubbleSubtitle: TextView? = null
    private var bubblePill: LinearLayout? = null
    private var bubbleDot: View? = null
    private var bubblePillLabel: TextView? = null

    val view: LinearLayout = context.column().apply {
        // The link's tap height already adds space above and below the heading.
        gap(13)
        addView(context.row().apply {
            weighted(context.displayLabel(context.getString(R.string.home_any_app), 19f).apply { isAccessibilityHeading = true })
            addView(context.button(context.getString(R.string.bubble_guide_complete), Emphasis.SEGMENT, onCompleteGuide).apply {
                setPaddingRelative(context.dp(12), paddingTop, 0, paddingBottom)
            }, LinearLayout.LayoutParams(-2, -2))
        })
        addView(context.brandCard().apply {
            setPadding(context.dp(15), context.dp(4), context.dp(15), context.dp(4))
            addView(buildFloatingBubbleRow(onFloatingBubbleClick), LinearLayout.LayoutParams(-1, -2))
            deviceRowDivider()
            addView(holdRow(holdGuideIsNew, onHoldGuide), LinearLayout.LayoutParams(-1, -2))
        }, LinearLayout.LayoutParams(-1, -2))
    }

    init {
        updateFloatingBubble(false)
    }

    fun updateFloatingBubble(active: Boolean) {
        val row = bubbleRow ?: return
        bubbleIconWell?.background = context.rounded(if (active) activePillFill else colors.surface2, 12)
        bubbleIcon?.imageTintList = ColorStateList.valueOf(if (active) colors.success else colors.slate)
        bubbleTitle?.text = if (active) context.getString(R.string.home_close_bubble) else context.getString(R.string.home_open_bubble)
        bubbleSubtitle?.text = if (active) {
            val activeWord = context.getString(R.string.home_active)
            SpannableString(context.getString(R.string.home_appears, activeWord)).apply {
                setSpan(ForegroundColorSpan(colors.success), 0, activeWord.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(StyleSpan(Typeface.BOLD), 0, activeWord.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        } else {
            context.getString(R.string.home_dictate)
        }
        bubblePill?.background = if (active) {
            context.rounded(activePillFill, 99, border = activePillBorder)
        } else {
            context.rounded(colors.surface2, 99)
        }
        bubbleDot?.visibility = if (active) View.VISIBLE else View.GONE
        bubblePillLabel?.apply {
            text = if (active) context.getString(R.string.home_on) else context.getString(R.string.home_off)
            setTextColor(if (active) colors.success else colors.soft)
        }
        row.contentDescription = if (active) {
            context.getString(R.string.home_close_description)
        } else {
            context.getString(R.string.home_open_description)
        }
        row.stateDescription = if (active) context.getString(R.string.home_on) else context.getString(R.string.home_off)
    }

    private fun buildFloatingBubbleRow(onClick: () -> Unit): LinearLayout {
        val icon = ImageView(context).apply {
            setImageResource(R.drawable.ic_floating_bubble)
            imageTintList = ColorStateList.valueOf(colors.slate)
            inaccessibleDecoration()
        }
        val iconWell = iconWell(icon)
        val title = context.label(context.getString(R.string.home_open_bubble), 15f, colors.ink, strong = true).apply {
            inaccessibleDecoration()
        }
        val subtitle = context.label(context.getString(R.string.home_dictate), 13f, colors.soft).apply {
            inaccessibleDecoration()
        }
        val dot = View(context).apply {
            background = context.rounded(colors.success, 4)
            visibility = View.GONE
            inaccessibleDecoration()
        }
        val pillLabel = context.label(context.getString(R.string.home_off), 12f, colors.soft, strong = true).apply {
            isSingleLine = true
            inaccessibleDecoration()
        }
        val pill = context.row().apply {
            setBaselineAligned(false)
            setPadding(context.dp(10), context.dp(4), context.dp(10), context.dp(4))
            background = context.rounded(colors.surface2, 99)
            inaccessibleDecoration()
            addView(dot, LinearLayout.LayoutParams(context.dp(7), context.dp(7)).apply {
                marginEnd = context.dp(5)
            })
            addView(pillLabel, LinearLayout.LayoutParams(-2, -2))
        }
        bubbleIconWell = iconWell
        bubbleIcon = icon
        bubbleTitle = title
        bubbleSubtitle = subtitle
        bubblePill = pill
        bubbleDot = dot
        bubblePillLabel = pillLabel
        return actionRow(onClick).apply {
            addView(iconWell, LinearLayout.LayoutParams(context.dp(38), context.dp(38)).apply {
                marginEnd = context.dp(12)
            })
            weighted(context.column().apply {
                addView(title)
                gap(3)
                addView(subtitle)
            })
            addView(pill, LinearLayout.LayoutParams(-2, -2).apply { marginStart = context.dp(10) })
            bubbleRow = this
        }
    }

    private fun holdRow(isNew: Boolean, onClick: () -> Unit) = actionRow(onClick).apply {
        addView(iconWell(ImageView(context).apply {
            setImageResource(R.drawable.ic_microphone)
            imageTintList = ColorStateList.valueOf(colors.slate)
            inaccessibleDecoration()
        }), LinearLayout.LayoutParams(context.dp(38), context.dp(38)).apply { marginEnd = context.dp(12) })
        weighted(context.column().apply {
            addView(context.label(context.getString(R.string.hold_to_talk_title), 15f, colors.ink, strong = true))
            gap(3)
            addView(context.label(context.getString(R.string.hold_row_help), 13f, colors.soft))
        })
        if (isNew) addView(context.label(context.getString(R.string.hold_new), 12f, colors.onSlate, strong = true).apply {
            setPadding(context.dp(10), context.dp(4), context.dp(10), context.dp(4))
            background = context.rounded(colors.slate, 99)
        }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = context.dp(10) })
        addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_settings_chevron)
            imageTintList = ColorStateList.valueOf(colors.soft)
            inaccessibleDecoration()
        }, LinearLayout.LayoutParams(context.dp(18), context.dp(18)).apply { marginStart = context.dp(6) })
    }

    private fun iconWell(icon: ImageView) = FrameLayout(context).apply {
        background = context.rounded(colors.surface2, 12)
        inaccessibleDecoration()
        addView(icon, FrameLayout.LayoutParams(context.dp(20), context.dp(20), Gravity.CENTER))
    }

    private fun actionRow(onClick: () -> Unit) = context.row().apply {
        setBaselineAligned(false)
        minimumHeight = context.dp(64)
        setPadding(0, context.dp(11), 0, context.dp(11))
        isClickable = true
        isFocusable = true
        background = RippleDrawable(
            ColorStateList.valueOf((colors.ink and 0x00ffffff) or 0x18000000),
            null,
            context.rounded(Color.WHITE, 12),
        )
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
            }
        }
        setOnClickListener { onClick() }
    }
}
