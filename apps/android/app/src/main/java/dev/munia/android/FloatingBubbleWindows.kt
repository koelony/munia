package dev.munia.android

import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Region
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/** Only a keyboard with a continuous touch region across the bottom can obscure the dock. */
internal fun keyboardAtBottom(region: Region, screen: Rect, bounds: BubbleBounds, tolerance: Int): BubbleKeyboard {
    val area = region.bounds
    val top = area.top - screen.top
    val navTop = screen.top + bounds.usableBottom
    if (area.isEmpty || !screen.contains(area) || top !in bounds.minY + 1 until bounds.usableBottom) {
        return BubbleKeyboard.Unknown
    }

    val left = screen.left + bounds.safeLeft + tolerance
    val right = screen.right - bounds.safeRight - tolerance
    if (left >= right) return BubbleKeyboard.Unknown
    if ((minOf(area.bottom, navTop) - area.top) * 100 < bounds.usableHeight * 18) return BubbleKeyboard.Unknown
    if (area.bottom < navTop - tolerance) return BubbleKeyboard.Clear

    val bottom = minOf(area.bottom, navTop)
    val middle = area.top + (bottom - area.top) / 2
    fun spansAt(y: Int) = !Region(Rect(left, y, right, y + 1)).op(region, Region.Op.DIFFERENCE)
    return if (spansAt(middle) && spansAt(maxOf(middle, bottom - tolerance.coerceAtLeast(1)))) {
        BubbleKeyboard.Bottom(top)
    } else BubbleKeyboard.Clear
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

    fun place(
        view: View, x: Int, y: Int, width: Int, height: Int, role: String, reason: String,
        touchable: Boolean = true, allowOffscreen: Boolean = false, watchOutside: Boolean = false,
    ) {
        val current = attached[view]
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
            (if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) or
            (if (allowOffscreen) WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS else 0) or
            (if (watchOutside) WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH else 0)
        if (current != null && current.flags == flags &&
            current.x == x && current.y == y && current.width == width && current.height == height
        ) return
        val params = WindowManager.LayoutParams(
            width, height, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, flags, PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            this.x = x
            this.y = y
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            setTitle("Munia bubble $role")
            setFitInsetsTypes(0)
        }
        runCatching {
            if (current == null) manager.addView(view, params)
            else manager.updateViewLayout(view, params)
        }
            .onSuccess {
                attached[view] = params
                when {
                    current == null -> MuniaLog.i("Bubble window added role=$role reason=$reason touchable=$touchable focusable=false")
                    current.flags != flags -> MuniaLog.i("Bubble window flags changed role=$role touchable=$touchable focusable=false")
                }
            }
            .onFailure { MuniaLog.i("Bubble window placement failed (${it.javaClass.simpleName})") }
    }

    fun remove(view: View?, reason: String) {
        if (view == null) return
        val params = attached.remove(view) ?: return
        accessibilityIds.remove(view)
        val touchable = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE == 0
        val role = params.title.toString().substringAfterLast(' ')
        MuniaLog.i("Bubble window remove requested role=$role reason=$reason touchable=$touchable")
        runCatching { manager.removeViewImmediate(view) }
            .onFailure { runCatching { manager.removeView(view) } }
    }
}
