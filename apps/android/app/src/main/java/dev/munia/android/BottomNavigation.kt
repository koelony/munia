package dev.munia.android

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import dev.munia.android.MainActivity.Screen

internal class BottomNavigation(
    context: Context,
    tabs: List<Screen>,
    selected: Screen,
    onSelect: (Screen) -> Unit,
) : LinearLayout(context) {
    private var accountTab: View? = null
    private var accountDot: View? = null

    init {
        val colors = context.brand
        orientation = VERTICAL
        setBackgroundColor(colors.surface)
        addView(divider(context), LayoutParams(-1, context.dp(1)))
        addView(context.row().apply {
            setPadding(context.dp(10), context.dp(4), context.dp(10), context.dp(4))
            tabs.forEach { tab ->
                val active = tab == selected
                val ink = if (active) colors.ink else colors.soft
                weighted(context.column().apply {
                    val title = context.getString(requireNotNull(tab.tabTitle))
                    contentDescription = title
                    tooltipText = title
                    isSelected = active
                    isFocusable = true
                    gravity = Gravity.CENTER
                    minimumHeight = context.dp(56)
                    setPadding(0, context.dp(3), 0, context.dp(3))
                    background = RippleDrawable(
                        ColorStateList.valueOf((ink and 0x00ffffff) or 0x22000000),
                        null,
                        context.rounded(colors.surface, 16),
                    )
                    accessibilityDelegate = object : AccessibilityDelegate() {
                        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                            super.onInitializeAccessibilityNodeInfo(host, info)
                            info.className = Button::class.java.name
                        }
                    }
                    setOnClickListener { onSelect(tab) }
                    addView(FrameLayout(context).apply {
                        addView(ImageView(context).apply {
                            setImageResource(if (active) tab.filledTabIcon else tab.tabIcon)
                            imageTintList = ColorStateList.valueOf(ink)
                            inaccessibleDecoration()
                        }, FrameLayout.LayoutParams(context.dp(30), context.dp(30), Gravity.CENTER))
                        if (tab == Screen.ACCOUNT) {
                            accountDot = View(context).apply {
                                background = context.rounded(colors.warning, 5)
                                visibility = GONE
                                inaccessibleDecoration()
                            }.also { dot ->
                                addView(dot, FrameLayout.LayoutParams(context.dp(7), context.dp(7), Gravity.TOP or Gravity.END).apply {
                                    topMargin = context.dp(1)
                                    marginEnd = context.dp(1)
                                })
                            }
                        }
                    }, LayoutParams(context.dp(42), context.dp(36)))
                    if (tab == Screen.ACCOUNT) accountTab = this
                })
            }
        }, LayoutParams(-1, -2))
    }

    fun showAccountAttention(needsSignIn: Boolean) {
        accountDot?.visibility = if (needsSignIn) VISIBLE else GONE
        accountTab?.stateDescription = if (needsSignIn) context.getString(R.string.sign_in_again) else null
    }

    private fun divider(context: Context) = View(context).apply {
        setBackgroundColor(context.brand.line)
        inaccessibleDecoration()
    }
}
