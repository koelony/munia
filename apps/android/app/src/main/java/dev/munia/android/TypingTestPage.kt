package dev.munia.android

import android.app.LocaleManager
import android.graphics.Rect
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The page behind "Measure typing speed" (plan `android-words-and-speed`). The person types one
 * sentence in this field with their own keyboard. Nothing outside this field is measured, and only
 * the resulting numbers are kept.
 */
internal class TypingTestPage(
    page: LinearLayout,
    private val stats: SpeedStats,
    private val hideKeyboard: () -> Unit,
    private val goHome: () -> Unit,
    private val now: () -> Long = SystemClock::uptimeMillis,
) {
    private val context = page.context
    private val colors = context.brand
    private val meter = TypingMeter()
    private var sentence = with(stats.totals) {
        // Pick a keyboard exercise independently of the app language.
        val languages = context.getSystemService(LocaleManager::class.java).systemLocales
            .takeUnless { it.isEmpty } ?: android.os.LocaleList.getDefault()
        TypingSentence.first(if (words > 0) dictatesCjk else null, List(languages.size(), languages::get))
    }
    private var field: EditText? = null
    private var status: TextView? = null
    private val card = context.brandCard()

    init {
        page.brandPageHeading(context.getString(R.string.typing_test_title), context.getString(R.string.typing_test_help))
        page.addView(card, LinearLayout.LayoutParams(-1, -2))
        showTest()
    }

    /** The keyboard picker takes the window focus. The time stops while the person chooses. */
    fun windowFocusChanged(focused: Boolean) {
        if (!focused) meter.interrupt()
    }

    private fun showTest() {
        meter.reset()
        meter.phrases = sentence.cjk
        card.removeAllViews()
        card.addView((if (context.isNarrow) context.column() else context.row()).apply {
            TypingSentence.entries.forEach { choice ->
                val button = context.button(context.getString(choice.title), if (choice == sentence) Emphasis.SELECTED else Emphasis.SEGMENT) {
                    if (choice != sentence) {
                        sentence = choice
                        showTest()
                    }
                }
                if (orientation == LinearLayout.VERTICAL) addView(button, LinearLayout.LayoutParams(-1, -2))
                else weighted(button)
            }
        }, LinearLayout.LayoutParams(-1, -2))
        card.gap(13)
        card.addView(context.label(sentence.text, 18f).apply { setLineSpacing(0f, 1.15f) })
        card.gap(13)
        val entry = context.brandEntry(context.getString(R.string.typing_test_field)).apply {
            // The hint names the field. A description would hide the typed text from screen readers.
            contentDescription = null
            // Suggestions, corrections and swipe typing stay on, as in a chat: this is how the person
            // normally types. Without the flag, some keyboards do not correct a field that has no new lines.
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            // One paragraph that wraps, so the keyboard offers Done where it would offer a new line.
            setHorizontallyScrolling(false)
            minLines = 3
            maxLines = 8
            setOnEditorActionListener { _, action, _ ->
                (action == EditorInfo.IME_ACTION_DONE).also { if (it) finish() }
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) =
                    meter.change(now(), count - before, text?.length ?: 0)
                override fun afterTextChanged(text: Editable?) = Unit
            })
        }
        field = entry
        card.addView(entry, LinearLayout.LayoutParams(-1, -2))
        card.gap(10)
        status = context.label(context.getString(R.string.typing_test_timing), 14f, colors.soft).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }.also(card::addView)
        card.gap(13)
        card.addView(context.button(context.getString(R.string.typing_test_done), Emphasis.PRIMARY, ::finish),
            LinearLayout.LayoutParams(-1, -2))
        card.gap(4)
        card.addView(context.button(context.getString(R.string.typing_test_restart), Emphasis.SEGMENT, ::showTest),
            LinearLayout.LayoutParams(-1, -2))
    }

    private fun finish() {
        val typed = field?.text ?: return
        when (val check = checkTyping(sentence, typed, meter)) {
            is TypingCheck.Measured -> {
                stats.saveTyping(check.result)
                showResult(check.result)
            }
            TypingCheck.DifferentText -> explain(R.string.typing_test_different)
            TypingCheck.NotTyped -> explain(R.string.typing_test_not_typed)
            TypingCheck.TooFast -> explain(R.string.typing_test_too_fast)
        }
    }

    private fun explain(reason: Int) {
        val label = status ?: return
        label.setText(reason)
        // The open keyboard can cover it.
        label.post { label.requestRectangleOnScreen(Rect(0, 0, label.width, label.height)) }
    }

    private fun showResult(result: TypingResult) {
        hideKeyboard()
        field = null
        status = null
        card.removeAllViews()
        card.addView(context.column().apply {
            isScreenReaderFocusable = true
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            addView(context.speedLabel(checkNotNull(result.wordsPerMinute), 2.6f))
            gap(6)
            addView(context.label(context.getString(R.string.typing_test_saved), 14f, colors.soft))
        })
        card.gap(15)
        card.addView(context.button(context.getString(R.string.typing_test_home), Emphasis.PRIMARY, goHome),
            LinearLayout.LayoutParams(-1, -2))
        card.gap(4)
        card.addView(context.button(context.getString(R.string.typing_test_restart), Emphasis.SEGMENT) {
            showTest()
        }, LinearLayout.LayoutParams(-1, -2))
    }
}
