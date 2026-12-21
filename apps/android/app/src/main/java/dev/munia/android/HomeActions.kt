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

/**
 * Unified "Use in any app" action card on Home: floating bubble toggle (when supported by the
 * build) and Keyboard guide entry, styled with Munia's card and list-row grammar.
 */
internal class HomeActions(
    private val context: Context,
    floatingBubbleAvailable: Boolean = BuildConfig.FLOATING_BUBBLE,
    onFloatingBubbleClick: () -> Unit,
    onKeyboardGuideClick: () -> Unit,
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
        gap(24)
        addView(context.displayLabel("Use in any app", 19f).apply { isAccessibilityHeading = true })
        gap(10)
        addView(context.brandCard().apply {
            setPadding(context.dp(15), context.dp(4), context.dp(15), context.dp(4))
            if (floatingBubbleAvailable) {
                addView(buildFloatingBubbleRow(onFloatingBubbleClick), LinearLayout.LayoutParams(-1, -2))
                deviceRowDivider()
            }
            addView(buildKeyboardGuideRow(onKeyboardGuideClick), LinearLayout.LayoutParams(-1, -2))
        }, LinearLayout.LayoutParams(-1, -2))
    }

    init {
        if (floatingBubbleAvailable) updateFloatingBubble(false)
    }

    fun updateFloatingBubble(active: Boolean) {
        val row = bubbleRow ?: return
        bubbleIconWell?.background = context.rounded(if (active) activePillFill else colors.surface2, 12)
        bubbleIcon?.imageTintList = ColorStateList.valueOf(if (active) colors.success else colors.slate)
        bubbleTitle?.text = if (active) "Close floating bubble" else "Open floating bubble"
        bubbleSubtitle?.text = if (active) {
            val activeWord = "Active"
            SpannableString("$activeWord · Appears in text fields").apply {
                setSpan(ForegroundColorSpan(colors.success), 0, activeWord.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(StyleSpan(Typeface.BOLD), 0, activeWord.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        } else {
            "Dictate over any keyboard"
        }
        bubblePill?.background = if (active) {
            context.rounded(activePillFill, 99, border = activePillBorder)
        } else {
            context.rounded(colors.surface2, 99)
        }
        bubbleDot?.visibility = if (active) View.VISIBLE else View.GONE
        bubblePillLabel?.apply {
            text = if (active) "On" else "Off"
            setTextColor(if (active) colors.success else colors.soft)
        }
        row.contentDescription = if (active) {
            "Close floating bubble, Active, appears in text fields"
        } else {
            "Open floating bubble, Dictate over any keyboard"
        }
        row.stateDescription = if (active) "On" else "Off"
    }

    private fun buildFloatingBubbleRow(onClick: () -> Unit): LinearLayout {
        val icon = ImageView(context).apply {
            setImageResource(R.drawable.ic_floating_bubble)
            imageTintList = ColorStateList.valueOf(colors.slate)
            inaccessibleDecoration()
        }
        val iconWell = iconWell(icon)
        val title = context.label("Open floating bubble", 15f, colors.ink, strong = true).apply {
            inaccessibleDecoration()
        }
        val subtitle = context.label("Dictate over any keyboard", 13f, colors.soft).apply {
            inaccessibleDecoration()
        }
        val dot = View(context).apply {
            background = context.rounded(colors.success, 4)
            visibility = View.GONE
            inaccessibleDecoration()
        }
        val pillLabel = context.label("Off", 12f, colors.soft, strong = true).apply {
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

    private fun buildKeyboardGuideRow(onClick: () -> Unit): LinearLayout {
        val icon = ImageView(context).apply {
            setImageResource(R.drawable.ic_keyboard)
            imageTintList = ColorStateList.valueOf(colors.slate)
            inaccessibleDecoration()
        }
        return actionRow(onClick).apply {
            contentDescription = "Open keyboard guide, Enable and practise Munia Keyboard"
            addView(iconWell(icon), LinearLayout.LayoutParams(context.dp(38), context.dp(38)).apply {
                marginEnd = context.dp(12)
            })
            weighted(context.column().apply {
                addView(context.label("Open keyboard guide", 15f, colors.ink, strong = true).apply {
                    inaccessibleDecoration()
                })
                gap(3)
                addView(context.label("Enable and practise Munia Keyboard", 13f, colors.soft).apply {
                    inaccessibleDecoration()
                })
            })
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_settings_chevron)
                imageTintList = ColorStateList.valueOf(colors.slate)
                inaccessibleDecoration()
            }, LinearLayout.LayoutParams(context.dp(18), context.dp(18)).apply {
                marginStart = context.dp(10)
            })
        }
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
