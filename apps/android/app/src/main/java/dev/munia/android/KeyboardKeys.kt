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
        if (index > 0 && !before[index - 1].isLetterOrDigit()) return before.length - index + 1
        while (index > 0 && before[index - 1].isLetterOrDigit()) index--
        return before.length - index
    }
}

/**
 * Backspace for Munia Keyboard. A tap deletes one character through a DEL key event, so the
 * editor handles selections and grapheme clusters. Holding repeats with acceleration and switches
 * to whole words after [BackspaceRepeat.WORDS_AFTER_MS].
 */
@SuppressLint("ClickableViewAccessibility", "ViewConstructor")
internal class BackspaceKey(
    context: Context,
    private val deleteChar: () -> Unit,
    private val deleteWord: () -> Unit,
) : ImageButton(context) {
    private val handler = Handler(Looper.getMainLooper())
    private var pressedAt = 0L
    private var repeats = 0
    private val repeat = object : Runnable {
        override fun run() {
            if (SystemClock.uptimeMillis() - pressedAt >= BackspaceRepeat.WORDS_AFTER_MS) deleteWord() else deleteChar()
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            handler.postDelayed(this, BackspaceRepeat.interval(++repeats))
        }
    }

    init {
        val colors = context.brand
        contentDescription = "Delete"
        tooltipText = "Delete. Hold to keep deleting."
        setImageResource(R.drawable.ic_backspace)
        setColorFilter(colors.slate)
        scaleType = ImageView.ScaleType.CENTER
        background = context.rounded(colors.paper, 12, colors.line)
        // TalkBack and switch access activate the key with a click.
        setOnClickListener { deleteChar() }
        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    isPressed = true
                    pressedAt = SystemClock.uptimeMillis()
                    repeats = 0
                    deleteChar()
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    handler.postDelayed(repeat, BackspaceRepeat.FIRST_REPEAT_MS)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isPressed = false
                    handler.removeCallbacks(repeat)
                }
            }
            true
        }
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(repeat)
        super.onDetachedFromWindow()
    }
}
