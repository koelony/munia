package dev.munia.android

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.RippleDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BulletSpan
import android.text.style.UnderlineSpan
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout

/** One release at a time, with stable controls so paging keeps accessibility focus. */
internal fun Context.newsCard(
    releases: List<ReleaseNotes> = androidNews(),
    onHoldGuide: (() -> Unit)? = null,
): LinearLayout {
    val guideNotes = listOf(getString(R.string.news_hold_guide), getString(R.string.news_hold))
    val version = label("", 16f, strong = true).apply { isAccessibilityHeading = true }
    val page = label("", 13f, brand.soft).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    val newer = newsArrow(R.string.news_newer).apply { scaleX = -1f }
    val older = newsArrow(R.string.news_older)
    val changes = column()
    var index = 0

    fun show(position: Int) {
        val entry = releases.getOrNull(position) ?: return
        index = position
        version.text = newsVersion(entry, releases)
        page.text = getString(R.string.news_page, index + 1, releases.size)
        page.contentDescription = getString(R.string.news_page_description, version.text, index + 1, releases.size)
        newer.isEnabled = index > 0
        older.isEnabled = index < releases.lastIndex
        changes.removeAllViews()
        var afterLink = false
        entry.changes.forEachIndexed { i, change ->
            val openGuide = onHoldGuide?.takeIf { change in guideNotes }
            // A link is tall enough to tap, which already spaces it from its neighbours.
            if (i > 0 && openGuide == null && !afterLink) changes.gap(6)
            afterLink = openGuide != null
            changes.addView(label(change, 14f, if (openGuide == null) brand.soft else brand.slate, strong = openGuide != null).apply {
                text = SpannableString(change).apply {
                    setSpan(BulletSpan(dp(8), brand.slate, dp(2)), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    if (openGuide != null) setSpan(UnderlineSpan(), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                if (openGuide != null) {
                    minHeight = dp(36)
                    gravity = Gravity.CENTER_VERTICAL
                    background = RippleDrawable(ColorStateList.valueOf(brand.surface2), null, rounded(Color.WHITE, 8))
                    accessibilityDelegate = object : View.AccessibilityDelegate() {
                        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                            super.onInitializeAccessibilityNodeInfo(host, info)
                            info.className = Button::class.java.name
                        }
                    }
                    setOnClickListener { openGuide() }
                }
            }, LinearLayout.LayoutParams(-1, -2))
        }
    }

    newer.setOnClickListener { show(index - 1) }
    older.setOnClickListener { show(index + 1) }
    show(0)
    val controls = row().apply {
        gravity = Gravity.CENTER
        addView(newer)
        addView(page)
        addView(older)
    }
    val card = brandCard().apply {
        if (isNarrow) {
            addView(version)
            addView(controls)
        } else {
            setPadding(dp(15), dp(4), dp(15), dp(15))
            addView(row().apply {
                weighted(version)
                addView(controls)
            })
        }
        addView(changes)
    }
    return column().apply {
        addView(displayLabel(getString(R.string.news_title), 19f).apply { isAccessibilityHeading = true })
        gap(10)
        addView(card, LinearLayout.LayoutParams(-1, -2))
    }
}

private fun Context.newsArrow(description: Int) = ImageButton(this).apply {
    contentDescription = getString(description)
    layoutParams = LinearLayout.LayoutParams(dp(MIN_TOUCH_DP), dp(MIN_TOUCH_DP))
    setImageResource(R.drawable.ic_settings_chevron)
    imageTintList = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_enabled), intArrayOf()),
        intArrayOf(brand.slate, brand.cardEdge),
    )
    background = RippleDrawable(ColorStateList.valueOf(brand.surface2), null, rounded(Color.WHITE, 24))
}
