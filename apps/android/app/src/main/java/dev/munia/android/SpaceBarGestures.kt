package dev.munia.android

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import kotlin.math.abs

@SuppressLint("ClickableViewAccessibility")
internal fun Button.attachSpaceBarGestures(
    move: (steps: Int) -> Boolean,
    openLayouts: (() -> Unit)?,
) {
    val drag = CursorDrag(context.resources.displayMetrics.density * CURSOR_STEP_DP)
    val slop = ViewConfiguration.get(context).scaledTouchSlop
    var x = 0f
    var y = 0f
    var dragging = false
    var held = false
    var multiTouch = false

    if (openLayouts != null) setOnLongClickListener {
        held = true
        openLayouts()
        true
    }

    fun cancelClick(event: MotionEvent) {
        val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
        onTouchEvent(cancel)
        cancel.recycle()
    }

    setOnTouchListener { _, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                x = event.rawX
                y = event.rawY
                dragging = false
                held = false
                multiTouch = false
                drag.reset()
                false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                multiTouch = true
                cancelClick(event)
                true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - x
                if (!held && !multiTouch && !dragging && abs(dx) > slop && abs(dx) > abs(event.rawY - y)) {
                    dragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    cancelClick(event)
                }
                if (dragging && !multiTouch) {
                    val steps = drag.feed(dx)
                    if (steps != 0) move(steps)
                    x = event.rawX
                }
                dragging || multiTouch
            }
            else -> dragging || multiTouch
        }
    }
    accessibilityDelegate = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(R.id.cursor_left, "Move cursor left"))
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(R.id.cursor_right, "Move cursor right"))
        }

        override fun performAccessibilityAction(host: View, action: Int, args: Bundle?) = when (action) {
            R.id.cursor_left -> move(-1)
            R.id.cursor_right -> move(1)
            else -> super.performAccessibilityAction(host, action, args)
        }
    }
}
