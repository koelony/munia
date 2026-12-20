package dev.munia.android

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import androidx.core.graphics.ColorUtils

internal class SourceChoiceCard(
    private val ui: Context,
    title: Int,
    detail: String,
    available: Boolean,
) : LinearLayout(ui) {
    private val check = ui.label("✓", 20f, ui.brand.slate, strong = true).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    init {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = ui.dp(67)
        setPaddingRelative(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10))
        isEnabled = available
        isFocusable = available
        val titleText = ui.getString(title)
        val detailText = detail
        if (available) contentDescription = "$titleText. $detailText"
        addView(ui.column().apply {
            if (available) importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(ui.label(titleText, 16f, if (available) ui.brand.ink else ui.brand.soft, strong = true))
            gap(2)
            addView(ui.label(detailText, 14f, ui.brand.soft))
        }, LayoutParams(0, -2, 1f))
        if (available) addView(check, LayoutParams(-2, -2).apply { marginStart = ui.dp(9) })
    }

    fun showSelection(selected: Boolean) {
        isSelected = selected
        check.visibility = if (selected) View.VISIBLE else View.INVISIBLE
        val colors = ui.brand
        val fill = when {
            !isEnabled -> colors.surface2
            selected -> ColorUtils.blendARGB(colors.surface, colors.slate, 0.12f)
            else -> colors.surface
        }
        val shape = ui.rounded(fill, 14, if (selected) colors.slate else colors.secondaryEdge)
        background = if (isEnabled) RippleDrawable(
            ColorStateList.valueOf(ColorUtils.setAlphaComponent(colors.slate, 38)), shape, null,
        ) else shape
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (isEnabled) info.className = Button::class.java.name
    }
}

internal enum class InferenceSource { CLOUD, DEVICE }

internal fun initialInferenceSource(onlineDevice: Boolean): InferenceSource =
    if (onlineDevice) InferenceSource.DEVICE else InferenceSource.CLOUD

private const val FREE_WEEKLY_WORDS = 2_000L

internal fun Context.freeCloudAllowance(words: FreeWords?): String {
    val number = java.text.NumberFormat.getIntegerInstance(resources.configuration.locales[0])
    val limit = number.format(words?.limit ?: FREE_WEEKLY_WORDS)
    if (words == null) return getString(R.string.source_choice_allowance, limit)
    return getString(R.string.source_choice_allowance_left, limit, number.format(words.left))
}

internal fun isOnlineSourceDevice(seenSeconds: Long, speechReady: Boolean, nowMs: Long): Boolean =
    speechReady && seenSeconds > 0 && nowMs - seenSeconds * 1000 in -5_000L until 60_000L
