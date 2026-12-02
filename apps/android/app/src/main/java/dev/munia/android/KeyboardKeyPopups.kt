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
    private class Press(
        val key: Button, val startedAt: Long, val startX: Float, val startY: Float,
        val path: LetterGesturePath,
    ) {
        var lastX = startX
        var decision = LetterGesture.TAP
        var holdX = startX
        var heldOptions = emptyList<String>()
        var selected = 0
        var holdAfterDelay: Runnable? = null
    }

    private val presses = mutableMapOf<Int, Press>()
    private var popupOwner: Press? = null
    private var menu: PopupMenu? = null

    @SuppressLint("ClickableViewAccessibility")
    fun attach(
        key: Button, secondary: String?, alternatives: () -> List<String>,
        isOnAnotherKey: (Float, Float) -> Boolean,
        choose: (String, Boolean) -> Unit,
    ) {
        val accessibility = context.getSystemService(AccessibilityManager::class.java)
        val density = context.resources.displayMetrics.density

        fun hold(press: Press) {
            if (popupOwner !== press || press.decision != LetterGesture.TAP ||
                press.heldOptions.isNotEmpty()
            ) return
            press.heldOptions = alternatives()
            if (press.heldOptions.isNotEmpty()) {
                press.holdX = press.lastX
                preview.dismiss()
                showChoices(key, press.heldOptions)
            }
        }

        fun track(press: Press, x: Float, y: Float, time: Long) {
            press.lastX = x
            if (press.heldOptions.isNotEmpty()) {
                if (popupOwner === press) {
                    val offset = (x - press.holdX) / optionWidth(press.heldOptions.size)
                    val index = floor(offset + .5f).toInt().coerceIn(0, press.heldOptions.lastIndex)
                    if (index != press.selected) {
                        press.selected = index
                        select(index)
                    }
                }
                return
            }
            val dx = (x - press.startX) / density
            val dy = (y - press.startY) / density
            val next = press.path.sample(dx, dy, time - press.startedAt,
                isOnAnotherKey(x, y), x < 0 || x >= key.width)
            if (next == LetterGesture.HOLD) {
                hold(press)
                return
            }
            if (next != LetterGesture.TAP) press.holdAfterDelay?.let(key::removeCallbacks)
            if (press.decision == next) return
            press.decision = next
            if (popupOwner === press) {
                if (next == LetterGesture.FLICK_DOWN && secondary != null) showPreview(key, secondary, flick = true)
                else if (next != LetterGesture.TAP) preview.dismiss()
            }
        }

        key.setOnTouchListener { _, event ->
            if (accessibility?.isTouchExplorationEnabled == true) return@setOnTouchListener false
            val index = event.actionIndex
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    val edgeInsets = (key.paddingLeft + key.paddingRight - context.dp(4)).coerceAtLeast(0)
                    val press = Press(key, event.eventTime, event.getX(index), event.getY(index),
                        LetterGesturePath((key.width - edgeInsets) / density))
                    presses[event.getPointerId(index)] = press
                    clearPopups()
                    popupOwner = press
                    key.isPressed = true
                    showPreview(key, key.text, flick = false)
                    if (alternatives().isNotEmpty()) {
                        press.holdAfterDelay = Runnable { hold(press) }.also {
                            key.postDelayed(it, LetterGesturePath.HOLD_MS)
                        }
                    }
                }
                MotionEvent.ACTION_MOVE -> for (pointer in 0 until event.pointerCount) {
                    val press = presses[event.getPointerId(pointer)]?.takeIf { it.key === key } ?: continue
                    for (i in 0 until event.historySize) {
                        track(press, event.getHistoricalX(pointer, i), event.getHistoricalY(pointer, i),
                            event.getHistoricalEventTime(i))
                    }
                    track(press, event.getX(pointer), event.getY(pointer), event.eventTime)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    val id = event.getPointerId(index)
                    val press = presses[id]
                    if (press?.key === key) {
                        track(press, event.getX(index), event.getY(index), event.eventTime)
                        release(id)
                        val held = press.heldOptions.getOrNull(press.selected)
                        when {
                            held != null -> choose(held, false)
                            press.decision == LetterGesture.FLICK_DOWN && secondary != null -> choose(secondary, true)
                            press.decision == LetterGesture.TAP -> key.performClick()
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL -> presses.filterValues { it.key === key }.keys.forEach(::release)
            }
            true
        }
        if (alternatives().isNotEmpty()) {
            key.setOnLongClickListener {
                clearPopups()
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

    private fun release(id: Int) {
        val press = presses.remove(id) ?: return
        press.holdAfterDelay?.let(press.key::removeCallbacks)
        press.key.isPressed = presses.values.any { it.key === press.key }
        if (popupOwner === press) clearPopups()
    }

    private fun clearPopups() {
        popupOwner = null
        preview.dismiss()
        choices.dismiss()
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
        presses.keys.toList().forEach(::release)
        clearPopups()
        menu?.dismiss()
        menu = null
    }
}
