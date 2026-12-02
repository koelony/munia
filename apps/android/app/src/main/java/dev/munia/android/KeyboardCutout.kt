package dev.munia.android

import android.graphics.Rect
import android.view.View
import android.view.ViewTreeObserver

/** Insets relative to the IME window, after the parent has handled navigation and waterfall edges. */
internal fun View.fitSideCutouts() {
    val location = IntArray(2)
    val bounds = Rect()
    val leftPadding = paddingLeft
    val rightPadding = paddingRight
    val fit = ViewTreeObserver.OnPreDrawListener {
        if (!isShown || width == 0 || height == 0) return@OnPreDrawListener true
        val cutout = rootWindowInsets?.displayCutout
        getLocationInWindow(location)
        val (left, top) = location
        bounds.set(left, top, left + width, top + height)
        val leftCutout = cutout?.boundingRectLeft?.takeIf { Rect.intersects(it, bounds) }
        val rightCutout = cutout?.boundingRectRight?.takeIf { Rect.intersects(it, bounds) }
        val start = maxOf(leftPadding, leftCutout?.let { it.right - left } ?: 0)
        val end = maxOf(rightPadding, rightCutout?.let { bounds.right - it.left } ?: 0)
        if (start == paddingLeft && end == paddingRight) return@OnPreDrawListener true
        setPadding(start, paddingTop, end, paddingBottom)
        // Wait for the common inset to be laid out before drawing the row or grid.
        false
    }
    addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            view.viewTreeObserver.addOnPreDrawListener(fit)
        }

        override fun onViewDetachedFromWindow(view: View) {
            view.viewTreeObserver.removeOnPreDrawListener(fit)
        }
    })
    if (isAttachedToWindow) viewTreeObserver.addOnPreDrawListener(fit)
}
