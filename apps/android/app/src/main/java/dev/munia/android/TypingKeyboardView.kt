package dev.munia.android

import android.annotation.SuppressLint
import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.LinearLayout

@SuppressLint("ViewConstructor")
internal class TypingKeyboardView(
    context: Context,
    state: KeyboardState,
    private val input: TypingInput,
    private val shapeWildcard: Boolean,
    private val toneHints: Boolean,
    private val feedback: TypingFeedback,
    private val size: TypingPanelSize,
    private val isCurrent: () -> Boolean,
    private val showPage: (KeyboardPage) -> Unit,
    private val showLayouts: (View) -> Unit,
    private val recentEmoji: () -> List<String>,
    private val recentsEligible: () -> Boolean,
    private val rememberEmoji: (String) -> Unit,
) : LinearLayout(context) {
    private val popups = KeyboardKeyPopups(context)
    private data class LetterKey(val key: Button, val letter: String, val tone: Char?)
    private val letters = mutableListOf<LetterKey>()
    private var shiftKey: Button? = null
    private val editor = state.editor
    private val chinese = state.mode == KeyboardMode.CHINESE
    private val shape = chinese && state.chineseLayout != ChineseLayout.JYUTPING
    private val showAccents = !chinese && editor?.kind == EditorKind.TEXT

    init {
        orientation = VERTICAL
        when {
            editor?.canEdit != true -> Unit
            state.page == KeyboardPage.EMOJI -> addEmoji(state.pageBeforeEmoji)
            state.page == KeyboardPage.NUMBER_PAD -> addNumberPad(TypingLayouts.numberPad(editor), editor)
            state.page == KeyboardPage.NUMBERS || state.page == KeyboardPage.SYMBOLS ->
                addSymbols(TypingLayouts.symbols(state.mode, state.page), editor)
            else -> addLetters(editor)
        }
        showShift(input.shift)
    }

    fun showShift(shift: Shift) {
        for ((key, letter, tone) in letters) {
            val latin = shift.letter(letter)
            val radical = CangjieKeys.radical(letter.first())
            key.text = when {
                shape -> smallKeyLabel(radical.toString(), latin)
                tone != null -> smallKeyLabel(latin, tone.toString())
                else -> latin
            }
            key.contentDescription = if (shape) cantonesePrefix(KeyboardDescriptions.radical(radical, latin), 1)
                else KeyboardDescriptions.letter(latin, tone)
        }
        shiftKey?.apply {
            text = if (shift == Shift.LOCKED) "⇪" else "⇧"
            isSelected = shift != Shift.LOWER
            contentDescription = "Shift"
            stateDescription = KeyboardDescriptions.shift(shift)
            setTextColor(if (isSelected) context.brand.onSlate else context.brand.ink)
            background = context.rounded(if (isSelected) context.brand.slate else context.brand.surface2, 12)
        }
    }

    private fun smallKeyLabel(primary: String, secondary: String) =
        android.text.SpannableString(if (size.compact) "$primary$secondary" else "$primary\n$secondary").apply {
            val start = primary.length + if (size.compact) 0 else 1
            setSpan(android.text.style.RelativeSizeSpan(.65f), start, length, 0)
        }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN && isCurrent()) input.dismissFollowUps()
        return super.dispatchTouchEvent(event)
    }

    fun dismissPopups() = popups.dismiss()

    override fun onDetachedFromWindow() {
        dismissPopups()
        super.onDetachedFromWindow()
    }

    private fun addLetters(editor: KeyboardEditor) {
        addRow(characterRow("qwertyuiop", topRow = true))
        addRow(characterRow("asdfghjkl"))
        addRow(context.row().apply {
            val shift = key("⇧") { input.tapShift() }.apply {
                tooltipText = "Shift. Double-tap or hold for Caps Lock."
                setOnLongClickListener {
                    if (isCurrent()) {
                        feedback.tap(this)
                        input.lockShift()
                    }
                    true
                }
            }
            shiftKey = shift
            addKey(shift, 1.4f)
            for (letter in "zxcvbnm") addKey(letterKey(letter, null))
            addKey(backspace(), 1.4f)
        })
        addView(context.row().apply {
            val count = if (editor.kind == EditorKind.URL) 6 else 5
            addFooterKey(pageKey("?123", "Numbers and symbols", KeyboardPage.NUMBERS), count)
            val separator = when (editor.kind) {
                EditorKind.URL -> "/"
                EditorKind.EMAIL -> "@"
                else -> if (chinese) "，" else ","
            }
            addFooterKey(textKey(separator), count)
            addFooterKey(spaceKey(literal = chinese).apply { fitSingleLine() }, count, 2f)
            addFooterKey(textKey(if (chinese) "。" else "."), count)
            if (editor.kind == EditorKind.URL) addFooterKey(textKey(".com"), count, .5f)
            addFooterKey(enterKey(editor), count, 1f)
        })
    }

    private fun addSymbols(layout: SymbolLayout, editor: KeyboardEditor) {
        for (symbols in layout.rows) addRow(literalRow(symbols))
        addView(context.row().apply {
            val emoji = editor.canChooseManualLayout
            val count = if (emoji) 6 else 5
            addFooterKey(pageKey("ABC", "Letters", KeyboardPage.LETTERS), count)
            val otherPageLabel = if (layout.otherPage == KeyboardPage.SYMBOLS) "=\\<" else "?123"
            val otherPageDescription = if (layout.otherPage == KeyboardPage.SYMBOLS) "More symbols" else "Numbers and symbols"
            addFooterKey(pageKey(otherPageLabel, otherPageDescription, layout.otherPage), count)
            if (emoji) addFooterKey(pageKey("☺", "Emoji", KeyboardPage.EMOJI), count)
            addFooterKey(spaceKey(literal = true).apply { fitSingleLine() }, count, 2f)
            addFooterKey(backspace(), count)
            addFooterKey(enterKey(editor), count, 1f)
        })
    }

    private fun addEmoji(returnPage: KeyboardPage) {
        val (label, description) = when (returnPage) {
            KeyboardPage.NUMBERS -> "?123" to "Return to numbers and symbols"
            KeyboardPage.SYMBOLS -> "=\\<" to "Return to more symbols"
            else -> "ABC" to "Return to letters"
        }
        addView(EmojiKeyboardView(context, recentEmoji, size, { key, emoji ->
            if (isCurrent()) {
                feedback.tap(key)
                input.insertEmoji(emoji, recentsEligible(), rememberEmoji)
            }
        }, pageKey(label, description, returnPage), spaceKey(literal = true), backspace()))
    }

    private fun addNumberPad(layout: NumberPadLayout, editor: KeyboardEditor) {
        for (digits in layout.rows) addRow(literalRow(digits))
        addView(context.row().apply {
            layout.extraKey?.let { addKey(textKey(it)) }
            addKey(backspace())
            addKey(enterKey(editor))
        })
    }

    private fun literalRow(symbols: List<String>) = context.row().apply {
        for (symbol in symbols) addKey(if (symbol.isEmpty()) View(context) else textKey(symbol))
    }

    private fun pageKey(label: String, description: String, page: KeyboardPage): Button =
        key(label) { showPage(page) }.apply {
            contentDescription = description
            fitSingleLine()
            setTextColor(context.brand.slate)
            background = context.rounded(context.brand.surface2, 12, context.brand.line)
        }

    private fun spaceKey(literal: Boolean = false): Button =
        key(context.getString(R.string.keyboard_space)) { input.space(literal) }.apply {
            if (editor?.canReadForDeletion == true) {
                val openLayouts: (() -> Unit)? = if (editor.canChooseManualLayout) {
                    { if (isCurrent()) showLayouts(this) }
                } else null
                tooltipText = if (openLayouts != null) "Space. Drag to move the cursor or hold to choose a layout."
                    else "Space. Drag to move the cursor."
                attachSpaceBarGestures(move = { steps ->
                    if (isCurrent() && input.moveCursor(steps)) {
                        feedback.tap(this)
                        true
                    } else false
                }, openLayouts = openLayouts)
            }
        }

    private fun addRow(row: LinearLayout) {
        addView(row)
        gap(size.gap)
    }

    private fun characterRow(characters: String, topRow: Boolean = false) = context.row().apply {
        for ((index, letter) in characters.withIndex()) {
            addKey(letterKey(letter, if (topRow) "1234567890"[index] else null))
        }
    }

    private fun letterKey(letter: Char, number: Char?): Button {
        val lower = letter.toString()
        val key = key(lower) { input.code(input.shift.letter(lower), letter = true) }
        val tone = number?.takeIf { chinese && !shape && toneHints && it in '1'..'6' }
        if (!size.compact && (shape || tone != null)) {
            key.isSingleLine = false
            key.maxLines = 2
        }
        letters.add(LetterKey(key, lower, tone))
        val accents = if (showAccents) when (letter) {
            'a' -> "áàâäãå"
            'e' -> "éèêë"
            'i' -> "íìîï"
            'o' -> "óòôöõ"
            'u' -> "úùûü"
            else -> ""
        } else ""
        popups.attach(
            key,
            alternatives = {
                if (shape && letter == 'x' && shapeWildcard) listOf("*")
                else listOfNotNull(number?.toString()) + accents.map { input.shift.letter(it.toString()) }
            },
            applySingleOnHold = chinese,
        ) { option ->
            if (isCurrent()) {
                feedback.tap(key)
                if (shape && option == "*" || chinese && !shape && number != null && number in '1'..'6' && input.isComposing) {
                    input.code(option, letter = false)
                } else {
                    input.commit(option, letter = option.first().isLetter())
                }
            }
        }
        return key
    }

    private fun key(text: String, action: () -> Unit) =
        context.control(text, context.brand.paper, context.brand.ink, context.brand.line) {}.apply {
            isSoundEffectsEnabled = false
            setOnClickListener {
                if (isCurrent()) {
                    feedback.tap(this)
                    action()
                }
            }
            setPadding(context.dp(2), 0, context.dp(2), 0)
            isSingleLine = true
            if (size.compact) {
                minimumHeight = context.dp(size.row)
                minHeight = minimumHeight
                includeFontPadding = false
                textSize = 11f
            }
        }

    private fun textKey(text: String) = key(text) { input.commit(text) }.apply {
        contentDescription = KeyboardDescriptions.symbol(text)
        if (text.length > 1) fitSingleLine()
        if (editor?.canChooseManualLayout == true && text in emojiShortcuts) {
            tooltipText = "${contentDescription}. Hold for emoji."
            setOnLongClickListener {
                if (isCurrent()) {
                    feedback.tap(this)
                    showPage(KeyboardPage.EMOJI)
                }
                true
            }
        }
    }

    private fun backspace(): BackspaceKey {
        var compositionOnly = false
        return BackspaceKey(context, deleteChar = {
            if (isCurrent()) input.delete()
        }, deleteRepeated = {
            if (isCurrent() && (!compositionOnly || input.isComposing)) input.delete(allowRevert = false)
        }, feedback = feedback::tap, onSwipeWord = if (editor?.canReadForDeletion == true) {
            { if (isCurrent()) input.deleteWord() }
        } else null, onPress = { compositionOnly = input.isComposing }).apply {
            if (size.compact) scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
        }
    }

    private fun enterKey(editor: KeyboardEditor): Button {
        val action = editor.enter as? EnterCommand.Action
        return key(action?.label ?: "↵", input::enter).apply {
            contentDescription = action?.label ?: context.getString(R.string.keyboard_enter)
            ellipsize = android.text.TextUtils.TruncateAt.END
            fitSingleLine()
        }
    }

    private fun Button.fitSingleLine() = setAutoSizeTextTypeUniformWithConfiguration(
        if (size.compact) 8 else 9, if (size.compact) 12 else 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP,
    )

    private fun LinearLayout.addFooterKey(view: View, count: Int, extra: Float = 0f) {
        val width = context.resources.configuration.screenWidthDp
        val minimum = footerKeyWidth(width, count)
        addView(view, LayoutParams(context.dp(minimum), context.dp(size.row), extra).apply {
            if (childCount > 0) marginStart = context.dp(3)
        })
    }

    private fun LinearLayout.addKey(view: View, weight: Float = 1f) {
        addView(view, LayoutParams(0, context.dp(size.row), weight).apply {
            if (childCount > 0) marginStart = context.dp(3)
        })
    }

    private companion object {
        val emojiShortcuts = setOf(",", "，", "。")
    }

}
