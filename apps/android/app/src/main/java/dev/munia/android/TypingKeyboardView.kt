package dev.munia.android

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout

@SuppressLint("ViewConstructor")
internal class TypingKeyboardView(
    context: Context,
    private val state: KeyboardState,
    private val input: TypingInput,
    private val shapeWildcard: Boolean,
    private val toneHints: Boolean,
    private val keyHints: Boolean,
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
    private data class LetterKey(val key: Button, val letter: String, val secondary: String?)
    private val letters = mutableListOf<LetterKey>()
    private var shiftKey: Button? = null
    private val editor = state.editor
    private val chinese = state.mode == KeyboardMode.CHINESE
    private val shape = chinese && state.chineseLayout != ChineseLayout.JYUTPING
    private val showAccents = !chinese && editor?.kind == EditorKind.TEXT
    init {
        orientation = VERTICAL
        isMotionEventSplittingEnabled = true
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
        for ((key, letter, secondary) in letters) {
            val latin = shift.letter(letter)
            val radical = CangjieKeys.radical(letter.first())
            key.text = if (shape) smallKeyLabel(radical.toString(), latin) else latin
            val label = if (shape) KeyboardDescriptions.radical(radical, latin) else latin
            val description = KeyboardDescriptions.letter(label, secondary)
            key.contentDescription = if (shape) cantonesePrefix(description, 1) else description
        }
        shiftKey?.apply {
            text = if (shift == Shift.LOCKED) "⇪" else "⇧"
            isSelected = shift != Shift.LOWER
            contentDescription = "Shift"
            stateDescription = KeyboardDescriptions.shift(shift)
            setTextColor(if (isSelected) context.brand.onSlate else context.brand.ink)
            typingFace(if (isSelected) context.brand.slate else context.brand.surface2, currentTextColor)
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
        if (size.number > 0) {
            val digits = TouchKeyRow(context, size.number).apply {
                for (digit in "1234567890") addKey(textKey(digit.toString()))
            }
            addView(digits, LayoutParams(-1, context.dp(size.number)))
        }
        addRow(characterRow("qwertyuiop", topRow = true))
        addRow(characterRow("asdfghjkl", stagger = true))
        addRow(TouchKeyRow(context, size.row).apply {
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
            addKey(shift, 3)
            for (letter in "zxcvbnm") addKey(letterKey(letter))
            addKey(backspace(), 3)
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
        addView(TouchKeyRow(context, size.row).apply {
            layout.extraKey?.let { addKey(textKey(it)) }
            addKey(backspace())
            addKey(enterKey(editor))
        })
    }

    private fun literalRow(symbols: List<String>) = TouchKeyRow(context, size.row).apply {
        for (symbol in symbols) {
            addKey(if (symbol.isEmpty()) View(context).apply { inaccessibleDecoration() } else textKey(symbol))
        }
    }

    private fun pageKey(label: String, description: String, page: KeyboardPage): Button =
        key(label) { showPage(page) }.apply {
            contentDescription = description
            fitSingleLine()
            setTextColor(context.brand.slate)
            typingFace(context.brand.surface2, currentTextColor, context.brand.line)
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

    private fun addRow(row: TouchKeyRow) {
        addView(row, LayoutParams(-1, context.dp(size.row)))
    }

    private fun characterRow(characters: String, topRow: Boolean = false, stagger: Boolean = false) =
        TouchKeyRow(context, size.row, stagger).apply {
            for (letter in characters) addKey(letterKey(letter, topRow))
        }

    private fun letterKey(letter: Char, topRow: Boolean = false): Button {
        val lower = letter.toString()
        val secondary = editor?.let { SecondaryKeys.forLetter(letter, state.mode, it.kind) }
        val tone = SecondaryKeys.toneDigit(secondary, state.chineseLayout.takeIf { chinese }, topRow)
        val button = HintedLetterButton(context, secondary.takeIf { keyHints }, tone != null && toneHints)
        val key = key(lower, button) { input.code(input.shift.letter(lower), letter = true) }
        if (!size.compact && shape) {
            key.isSingleLine = false
            key.maxLines = 2
        }
        letters.add(LetterKey(key, lower, secondary))
        if (secondary != null) addSecondaryActions(key, secondary, tone)
        val accents = if (showAccents) when (letter) {
            'a' -> "áàâäãå"
            'e' -> "éèêë"
            'i' -> "íìîï"
            'o' -> "óòôöõ"
            'u' -> "úùûü"
            else -> ""
        } else ""
        popups.attach(key, secondary, alternatives = {
            buildList {
                secondary?.let(::add)
                if (shape && letter == 'x' && shapeWildcard) add("*")
                for (accent in accents) add(input.shift.letter(accent.toString()))
            }
        }, isOnAnotherKey = { x, y -> isOnAnotherKey(key, x, y) }) { option, flick ->
            if (isCurrent()) {
                feedback.tap(key)
                if (!flick && (shape && option == "*" || tone?.toString() == option && input.isComposing)) {
                    input.code(option, letter = false)
                } else {
                    input.commit(option, letter = option.first().isLetter())
                }
            }
        }
        return key
    }

    private fun isOnAnotherKey(key: Button, localX: Float, localY: Float): Boolean {
        val startRow = key.parent as? ViewGroup ?: return false
        val x = startRow.left + key.left + localX
        val y = startRow.top + key.top + localY
        for (index in 0 until childCount) {
            val row = getChildAt(index) as? ViewGroup ?: continue
            if (y < row.top || y >= row.bottom || x < row.left || x >= row.right) continue
            for (column in 0 until row.childCount) {
                val cell = row.getChildAt(column)
                if (cell.isClickable && x >= row.left + cell.left && x < row.left + cell.right) {
                    return cell !== key
                }
            }
        }
        return false
    }

    private fun addSecondaryActions(key: Button, secondary: String, tone: Char?) {
        val literal = AccessibilityNodeInfo.AccessibilityAction(
            R.id.insert_secondary,
            context.getString(R.string.keyboard_insert_secondary, KeyboardDescriptions.symbol(secondary)),
        )
        val enterTone = tone?.let {
            AccessibilityNodeInfo.AccessibilityAction(R.id.enter_tone,
                context.getString(R.string.keyboard_enter_tone, it.toString()))
        }
        key.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.addAction(literal)
                if (enterTone != null && input.isComposing) info.addAction(enterTone)
            }

            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                if (isCurrent() && (action == literal.id ||
                        enterTone != null && action == enterTone.id && input.isComposing)
                ) {
                    feedback.tap(key)
                    if (action == literal.id) input.commit(secondary) else input.code(secondary, letter = false)
                    return true
                }
                return super.performAccessibilityAction(host, action, args)
            }
        }
    }

    private fun key(text: String, button: Button = Button(context), action: () -> Unit) =
        context.control(text, context.brand.paper, context.brand.ink, context.brand.line, button = button) {}.apply {
            isSoundEffectsEnabled = false
            setOnClickListener {
                if (isCurrent()) {
                    feedback.tap(this)
                    action()
                }
            }
            typingFace(context.brand.paper, context.brand.ink, context.brand.line)
            isSingleLine = true
            if (size.compact) {
                minimumHeight = context.dp(size.row)
                minHeight = minimumHeight
                includeFontPadding = false
                textSize = 14f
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
            typingFace(context.brand.paper, context.brand.slate, context.brand.line)
            if (size.compact) scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
        }
    }

    private fun enterKey(editor: KeyboardEditor): Button {
        val action = editor.enter as? EnterCommand.Action
        return key(action?.label ?: "↵", action = input::enter).apply {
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
        addView(view, LayoutParams(context.dp(minimum), context.dp(size.row), extra))
    }

    private companion object {
        val emojiShortcuts = setOf(",", "，", "。")
    }

}
