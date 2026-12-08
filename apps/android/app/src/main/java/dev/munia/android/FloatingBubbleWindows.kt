package dev.munia.android

import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Region
import android.view.Gravity
import android.view.View
import android.view.WindowManager

internal data class BubbleKeyboardReading(val top: Int, val canLearn: Boolean)

/** Accept only a keyboard with a continuous touch region across the usable bottom. */
internal fun spanningKeyboard(region: Region, screen: Rect, bounds: BubbleBounds, tolerance: Int): BubbleKeyboardReading? {
    val area = region.bounds
    val top = area.top - screen.top
    val navTop = screen.bottom - bounds.safeBottom
    val left = screen.left + bounds.safeLeft + tolerance
    val right = screen.right - bounds.safeRight - tolerance
    if (area.isEmpty || left >= right || top !in bounds.minY + 1 until bounds.screenHeight - bounds.safeBottom ||
        area.bottom < navTop - tolerance
    ) return null

    val usableHeight = navTop - screen.top - bounds.safeTop
    val keyboardHeight = navTop - area.top
    if (keyboardHeight * 100 < usableHeight * 18) return null

    val bottom = minOf(area.bottom, navTop)
    val middle = area.top + (bottom - area.top) / 2
    fun spansAt(y: Int) = !Region(Rect(left, y, right, y + 1)).op(region, Region.Op.DIFFERENCE)
    if (!spansAt(middle) || !spansAt(maxOf(middle, bottom - tolerance.coerceAtLeast(1)))) return null
    return BubbleKeyboardReading(top, canLearn = keyboardHeight * 100 <= usableHeight * 65)
}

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
