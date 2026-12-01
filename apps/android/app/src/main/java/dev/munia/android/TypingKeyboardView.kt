package dev.munia.android

import android.annotation.SuppressLint
import android.content.Context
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
    private val isCurrent: () -> Boolean,
    private val showPage: (KeyboardPage) -> Unit,
) : LinearLayout(context) {
    private val popups = KeyboardKeyPopups(context)
    private data class LetterKey(val key: Button, val letter: String, val tone: Char?)
    private val letters = mutableListOf<LetterKey>()
    private var shiftKey: Button? = null
    private val chinese = state.mode == KeyboardMode.CHINESE
    private val shape = chinese && state.chineseLayout != ChineseLayout.JYUTPING
    private val showAccents = !chinese && state.editor?.kind == EditorKind.TEXT

    init {
        orientation = VERTICAL
        val editor = state.editor
        when {
            editor?.canEdit != true -> Unit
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
            key.text = when {
                shape -> smallKeyLabel(CangjieKeys.radical(letter.first()).toString(), latin)
                tone != null -> smallKeyLabel(latin, tone.toString())
                else -> latin
            }
        }
        shiftKey?.apply {
            text = if (shift == Shift.LOCKED) "⇪" else "⇧"
            isSelected = shift != Shift.LOWER
            contentDescription = when (shift) {
                Shift.LOWER -> "Shift off"
                Shift.AUTO -> "Automatic Shift"
                Shift.ONE_SHOT -> "Shift on for the next letter"
                Shift.LOCKED -> "Caps Lock on"
            }
            setTextColor(if (isSelected) context.brand.onSlate else context.brand.ink)
            background = context.rounded(if (isSelected) context.brand.slate else context.brand.surface2, 12)
        }
    }

    private fun smallKeyLabel(primary: String, secondary: String) =
        android.text.SpannableString("$primary\n$secondary").apply {
            setSpan(android.text.style.RelativeSizeSpan(.65f), primary.length + 1, length, 0)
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
            addKey(pageKey("?123", "Numbers and symbols", KeyboardPage.NUMBERS), 1.2f)
            when (editor.kind) {
                EditorKind.URL -> addKey(textKey("/"))
                EditorKind.EMAIL -> addKey(textKey("@"))
                else -> addKey(textKey(if (chinese) "，" else ","))
            }
            addKey(spaceKey(literal = chinese), 3f)
            addKey(textKey(if (chinese) "。" else "."))
            if (editor.kind == EditorKind.URL) addKey(textKey(".com"), 1.1f)
            addKey(enterKey(editor), 1.5f)
        })
    }

    private fun addSymbols(layout: SymbolLayout, editor: KeyboardEditor) {
        for (symbols in layout.rows) addRow(literalRow(symbols))
        addView(context.row().apply {
            addKey(pageKey("ABC", "Letters", KeyboardPage.LETTERS), 1.2f)
            val otherPageLabel = if (layout.otherPage == KeyboardPage.SYMBOLS) "=\\<" else "?123"
            val otherPageDescription = if (layout.otherPage == KeyboardPage.SYMBOLS) "More symbols" else "Numbers and symbols"
            addKey(pageKey(otherPageLabel, otherPageDescription, layout.otherPage), 1.2f)
            addKey(spaceKey(literal = true), 2.5f)
            addKey(backspace(), 1.4f)
            addKey(enterKey(editor), 1.5f)
        })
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
            setTextColor(context.brand.slate)
            background = context.rounded(context.brand.surface2, 12, context.brand.line)
        }

    private fun spaceKey(literal: Boolean = false): Button =
        key(context.getString(R.string.keyboard_space)) {
            input.space(literal)
        }

    private fun addRow(row: LinearLayout) {
        addView(row)
        gap(4)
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
        if (shape || tone != null) {
            key.isSingleLine = false
            key.maxLines = 2
        }
        if (shape) key.contentDescription = "${CangjieKeys.radical(letter)}, $letter"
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
        }

    private fun textKey(text: String) = key(text) { input.commit(text) }

    private fun backspace(): BackspaceKey {
        var compositionOnly = false
        return BackspaceKey(context, deleteChar = {
            if (isCurrent()) {
                compositionOnly = input.isComposing
                input.delete()
            }
        }, deleteRepeated = {
            if (isCurrent() && (!compositionOnly || input.isComposing)) input.delete()
        }, feedback = feedback::tap)
    }

    private fun enterKey(editor: KeyboardEditor): Button {
        val action = editor.enter as? EnterCommand.Action
        return key(action?.label ?: "↵", input::enter).apply {
            contentDescription = action?.label ?: context.getString(R.string.keyboard_enter)
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
    }

    private fun LinearLayout.addKey(view: View, weight: Float = 1f) {
        addView(view, LayoutParams(0, context.dp(MIN_TOUCH_DP), weight).apply {
            if (childCount > 0) marginStart = context.dp(3)
        })
    }
}
