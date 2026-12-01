package dev.munia.android

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView

/** How much a held Backspace deletes, and when the next repeat fires. */
internal object BackspaceRepeat {
    const val FIRST_REPEAT_MS = 400L
    private const val START_INTERVAL_MS = 100L
    private const val MIN_INTERVAL_MS = 35L
    /** After this long, each repeat deletes the previous word instead of one character. */
    const val WORDS_AFTER_MS = 1000L

    fun interval(repeats: Int): Long =
        maxOf(MIN_INTERVAL_MS, (START_INTERVAL_MS * Math.pow(0.85, repeats.toDouble())).toLong())

    /** Characters to delete before the cursor to remove trailing spaces and the word before them. */
    fun wordLength(before: CharSequence): Int {
        var index = before.length
        while (index > 0 && before[index - 1].isWhitespace()) index--
        if (index > 0 && !before[index - 1].isLetterOrDigit()) {
            return before.length - index + lastGraphemeLength(before.subSequence(0, index))
        }
        while (index > 0 && before[index - 1].isLetterOrDigit()) index--
        return before.length - index
    }
}

/**
 * Backspace for Munia Keyboard. Holding repeats with acceleration. Voice can supply a separate
 * word action after [BackspaceRepeat.WORDS_AFTER_MS].
 */
@SuppressLint("ClickableViewAccessibility", "ViewConstructor")
internal class BackspaceKey(
    context: Context,
    private val deleteChar: () -> Unit,
    private val deleteWord: () -> Unit = deleteChar,
    private val deleteRepeated: (() -> Unit)? = null,
    private val feedback: ((View) -> Unit)? = null,
    private val onSwipeWord: (() -> Unit)? = null,
    private val onPress: (() -> Unit)? = null,
) : ImageButton(context) {
    private val handler = Handler(Looper.getMainLooper())
    private var pressedAt = 0L
    private var repeats = 0
    private var startX = 0f
    private var startY = 0f
    private var swiped = false
    private var cancelled = false
    private val repeat = object : Runnable {
        override fun run() {
            if (deleteRepeated != null) deleteRepeated()
            else if (SystemClock.uptimeMillis() - pressedAt >= BackspaceRepeat.WORDS_AFTER_MS) deleteWord()
            else deleteChar()
            tapFeedback()
            handler.postDelayed(this, BackspaceRepeat.interval(++repeats))
        }
    }

    init {
        val colors = context.brand
        contentDescription = "Delete"
        tooltipText = if (onSwipeWord == null) "Delete. Hold to keep deleting."
            else "Delete. Swipe left to delete a word, or hold to keep deleting."
        if (onSwipeWord != null) accessibilityDelegate = object : AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(
                    R.id.delete_word, "Delete previous word",
                ))
            }

            override fun performAccessibilityAction(host: View, action: Int, args: android.os.Bundle?): Boolean {
                if (action != R.id.delete_word) return super.performAccessibilityAction(host, action, args)
                onSwipeWord()
                tapFeedback()
                return true
            }
        }
        setImageResource(R.drawable.ic_backspace)
        setColorFilter(colors.slate)
        scaleType = ImageView.ScaleType.CENTER
        background = context.rounded(colors.paper, 12, colors.line)
        // TalkBack and switch access activate the key with a click.
        if (feedback != null) isSoundEffectsEnabled = false
        setOnClickListener {
            deleteChar()
            feedback?.invoke(this)
        }
        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    isPressed = true
                    pressedAt = SystemClock.uptimeMillis()
                    repeats = 0
                    onPress?.invoke()
                    if (onSwipeWord == null) {
                        deleteChar()
                        tapFeedback()
                    } else {
                        startX = event.rawX
                        startY = event.rawY
                        swiped = false
                        cancelled = false
                    }
                    handler.postDelayed(repeat, BackspaceRepeat.FIRST_REPEAT_MS)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (onSwipeWord != null && !swiped && !cancelled && repeats == 0) {
                        val dx = startX - event.rawX
                        if (dx >= context.dp(24) && dx > kotlin.math.abs(event.rawY - startY)) {
                            swiped = true
                            handler.removeCallbacks(repeat)
                        }
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN -> if (onSwipeWord != null) {
                    cancelled = true
                    handler.removeCallbacks(repeat)
                } else Unit
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isPressed = false
                    handler.removeCallbacks(repeat)
                    if (event.actionMasked == MotionEvent.ACTION_UP && onSwipeWord != null && !cancelled) {
                        if (swiped) {
                            onSwipeWord()
                            tapFeedback()
                        } else if (repeats == 0) performClick()
                    }
                }
            }
            true
        }
    }

    private fun tapFeedback() {
        if (feedback == null) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) else feedback.invoke(this)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(repeat)
        super.onDetachedFromWindow()
    }
}

internal const val CURSOR_STEP_DP = 11f

/** Turns horizontal drag distance into whole cursor steps, carrying the remainder. */
internal class CursorDrag(private val stepPx: Float) {
    private var carried = 0f

    /** Returns signed steps for a drag of [dx] pixels: negative is left, positive is right. */
    fun feed(dx: Float): Int {
        carried += dx
        val steps = (carried / stepPx).toInt()
        carried -= steps * stepPx
        return steps
    }

    fun reset() {
        carried = 0f
    }
}

/**
 * A slim strip that moves the text cursor like Gboard's space-bar drag: one character per
 * [CURSOR_STEP_DP] of horizontal movement, with a light haptic tick. A tap does nothing.
 */
@SuppressLint("ClickableViewAccessibility", "ViewConstructor")
internal class CursorPad(context: Context, private val move: (left: Boolean) -> Unit) :
    android.widget.TextView(context) {
    private val drag = CursorDrag(context.resources.displayMetrics.density * CURSOR_STEP_DP)
    private var lastX = 0f

    init {
        val colors = context.brand
        setText(R.string.cursor_pad)
        textSize = 13f
        setTextColor(colors.soft)
        gravity = android.view.Gravity.CENTER
        minHeight = context.dp(MIN_TOUCH_DP)
        background = android.graphics.drawable.InsetDrawable(context.rounded(colors.surface2, 12), 0, context.dp(5), 0, context.dp(5))
        contentDescription = context.getString(R.string.cursor_pad_description)
        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    lastX = event.x
                    drag.reset()
                    isPressed = true
                }
                MotionEvent.ACTION_MOVE -> {
                    val steps = drag.feed(event.x - lastX)
                    lastX = event.x
                    repeat(kotlin.math.abs(steps)) { move(steps < 0) }
                    if (steps != 0) performHapticFeedback(HapticFeedbackConstants.TEXT_HANDLE_MOVE)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> isPressed = false
            }
            true
        }
        accessibilityDelegate = object : AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(LEFT, "Move cursor left"))
                info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(RIGHT, "Move cursor right"))
            }

            override fun performAccessibilityAction(host: View, action: Int, args: android.os.Bundle?): Boolean = when (action) {
                LEFT -> { move(true); true }
                RIGHT -> { move(false); true }
                else -> super.performAccessibilityAction(host, action, args)
            }
        }
    }

    private companion object {
        val LEFT = R.id.cursor_left
        val RIGHT = R.id.cursor_right
    }
}
