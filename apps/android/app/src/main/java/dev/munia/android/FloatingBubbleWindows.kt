package dev.munia.android

import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/** A transparent drawing surface, plus bounds-limited controls in separate windows. */
internal class FloatingBubbleWindows(private val manager: WindowManager) {
    private val attached = mutableMapOf<View, WindowManager.LayoutParams>()
    private val accessibilityIds = mutableMapOf<View, Int>()

    fun contains(view: View?) = view in attached

    fun ownsAccessibilityWindow(windowId: Int): Boolean {
        if (windowId < 0 || windowId == Int.MAX_VALUE) return false
        return attached.keys.any { view ->
            val id = accessibilityIds[view] ?: view.takeIf { it.isAttachedToWindow }
                ?.createAccessibilityNodeInfo()?.windowId?.takeIf { it in 0 until Int.MAX_VALUE }
                ?.also { accessibilityIds[view] = it }
            windowId == id
        }
    }

    fun place(view: View, x: Int, y: Int, width: Int, height: Int, touchable: Boolean = true, allowOffscreen: Boolean = false) {
        val current = attached[view]
        if (current != null) {
            if (current.x == x && current.y == y && current.width == width && current.height == height) return
            current.x = x
            current.y = y
            current.width = width
            current.height = height
            runCatching { manager.updateViewLayout(view, current) }
            return
        }
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        val params = WindowManager.LayoutParams(
            width, height, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags or (if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) or
                (if (allowOffscreen) WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS else 0),
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            this.x = x
            this.y = y
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            setFitInsetsTypes(0)
        }
        runCatching { manager.addView(view, params) }
            .onSuccess { attached[view] = params }
            .onFailure { MuniaLog.i("Floating overlay addView failed (${it.javaClass.simpleName})") }
    }

    fun remove(view: View?) {
        if (view == null || attached.remove(view) == null) return
        accessibilityIds.remove(view)
        runCatching { manager.removeViewImmediate(view) }
            .onFailure { runCatching { manager.removeView(view) } }
    }
}
