package dev.munia.android

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.PopupWindow
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.floor

/** Owns the preview, physical hold choices and accessible long-click menu. */
internal class KeyboardKeyPopups(private val context: Context) {
    private val glyph = context.label("", 25f, strong = true).apply {
        gravity = Gravity.CENTER
        inaccessibleDecoration()
    }
    private val preview = popup(glyph, context.dp(56), context.dp(56))
    private val options = context.row().apply {
        background = context.rounded(context.brand.surface, KEY_RADIUS, context.brand.line)
        inaccessibleDecoration()
    }
    private val choices = popup(options, 0, context.dp(48))
    private var selected = 0
    private var menu: PopupMenu? = null
    private var cancelPress: (() -> Unit)? = null

    @SuppressLint("ClickableViewAccessibility")
    fun attach(
        key: Button, secondary: String?, alternatives: () -> List<String>,
        choose: (String, Boolean) -> Unit,
    ) {
        val accessibility = context.getSystemService(AccessibilityManager::class.java)
        val density = context.resources.displayMetrics.density
        var path: LetterGesturePath? = null
        var holdOptions = emptyList<String>()
        var startX = 0f
        var startY = 0f
        var decision = LetterGesture.TAP

        fun hold() {
            if (path == null || decision != LetterGesture.TAP) return
            holdOptions = alternatives()
            if (holdOptions.isNotEmpty()) {
                preview.dismiss()
                showChoices(key, holdOptions)
            }
        }
        val holdAfterDelay = Runnable { hold() }
        fun clear() {
            key.removeCallbacks(holdAfterDelay)
            key.isPressed = false
            path = null
            holdOptions = emptyList()
            preview.dismiss()
            choices.dismiss()
        }

        fun track(x: Float, y: Float, elapsed: Long) {
            val dx = (x - startX) / density
            val dy = (y - startY) / density
            if (holdOptions.isNotEmpty()) {
                if (abs(dx) > LetterGesturePath.JITTER_DP) {
                    val location = IntArray(2)
                    key.getLocationOnScreen(location)
                    val screenX = location[0] + x
                    options.getLocationOnScreen(location)
                    select(floor((screenX - location[0]) / optionWidth(holdOptions.size)).toInt()
                        .coerceIn(0, holdOptions.lastIndex))
                }
                return
            }
            val next = path?.sample(dx, dy, elapsed, y < 0 || y >= key.height, x < 0 || x >= key.width)
                ?: return
            if (next == LetterGesture.HOLD) {
                hold()
                return
            }
            if (next != LetterGesture.TAP) key.removeCallbacks(holdAfterDelay)
            if (decision == next) return
            decision = next
            if (next == LetterGesture.FLICK_DOWN && secondary != null) showPreview(key, secondary, flick = true)
            else if (next != LetterGesture.TAP) preview.dismiss()
        }

        key.setOnTouchListener { _, event ->
            if (accessibility?.isTouchExplorationEnabled == true) return@setOnTouchListener false
            val elapsed = event.eventTime - event.downTime
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelPress?.invoke()
                    cancelPress = ::clear
                    startX = event.x
                    startY = event.y
                    decision = LetterGesture.TAP
                    val edgeInsets = (key.paddingLeft + key.paddingRight - context.dp(4)).coerceAtLeast(0)
                    path = LetterGesturePath((key.width - edgeInsets) / density)
                    key.isPressed = true
                    showPreview(key, key.text, flick = false)
                    if (alternatives().isNotEmpty()) key.postDelayed(holdAfterDelay, LetterGesturePath.HOLD_MS)
                }
                MotionEvent.ACTION_MOVE -> {
                    for (i in 0 until event.historySize) {
                        track(event.getHistoricalX(i), event.getHistoricalY(i), event.getHistoricalEventTime(i) - event.downTime)
                    }
                    track(event.x, event.y, elapsed)
                }
                MotionEvent.ACTION_UP -> if (path != null) {
                    track(event.x, event.y, elapsed)
                    val held = holdOptions.getOrNull(selected)
                    val action = decision
                    clear()
                    cancelPress = null
                    when {
                        held != null -> choose(held, false)
                        action == LetterGesture.FLICK_DOWN && secondary != null -> choose(secondary, true)
                        action == LetterGesture.TAP -> key.performClick()
                    }
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                    clear()
                    cancelPress = null
                }
            }
            true
        }
        if (alternatives().isNotEmpty()) {
            key.setOnLongClickListener {
                preview.dismiss()
                menu?.dismiss()
                menu = PopupMenu(context, key).apply {
                    for (option in alternatives()) {
                        menu.add(option).setOnMenuItemClickListener {
                            choose(option, false)
                            true
                        }
                    }
                    show()
                }
                true
            }
        }
    }

    private fun popup(content: View, width: Int, height: Int) = PopupWindow(content, width, height).apply {
        isTouchable = false
        elevation = context.dp(5).toFloat()
    }

    private fun showPreview(key: Button, value: CharSequence, flick: Boolean) {
        glyph.text = value
        glyph.setTextColor(if (flick) context.brand.onSlate else context.brand.ink)
        glyph.background = context.rounded(if (flick) context.brand.slate else context.brand.paper,
            KEY_RADIUS, context.brand.line)
        if (!preview.isShowing) anchor(preview, key)
    }

    private fun optionWidth(count: Int) = minOf(context.dp(44), context.resources.displayMetrics.widthPixels / count)

    private fun showChoices(key: Button, all: List<String>) {
        choices.dismiss()
        options.removeAllViews()
        val width = optionWidth(all.size)
        for (option in all) {
            options.addView(context.label(option, 19f).apply { gravity = Gravity.CENTER },
                LinearLayout.LayoutParams(width, context.dp(48)))
        }
        choices.width = width * all.size
        select(0)
        anchor(choices, key)
    }

    private fun select(index: Int) {
        selected = index
        for (i in 0 until options.childCount) {
            val choice = options.getChildAt(i) as TextView
            choice.setTextColor(if (i == index) context.brand.onSlate else context.brand.ink)
            choice.background = context.rounded(if (i == index) context.brand.slate else context.brand.surface, KEY_RADIUS)
        }
    }

    private fun anchor(window: PopupWindow, key: Button) {
        window.animationStyle = if (ValueAnimator.areAnimatorsEnabled()) -1 else 0
        val center = (key.width + key.paddingLeft - key.paddingRight) / 2
        window.showAsDropDown(key, center - window.width / 2, -key.height - window.height, Gravity.NO_GRAVITY)
    }

    fun dismiss() {
        cancelPress?.invoke()
        cancelPress = null
        preview.dismiss()
        choices.dismiss()
        menu?.dismiss()
        menu = null
    }
}
