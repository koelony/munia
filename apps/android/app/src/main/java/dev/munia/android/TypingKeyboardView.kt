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
    private val isCurrent: () -> Boolean,
    private val showPage: (KeyboardPage) -> Unit,
) : LinearLayout(context) {
    private val popups = KeyboardKeyPopups(context)
    private val letters = mutableListOf<Pair<Button, String>>()
    private var shiftKey: Button? = null
    private val showAccents = state.editor?.kind == EditorKind.TEXT

    init {
        orientation = VERTICAL
        val editor = state.editor
        when {
            editor?.canEdit != true -> Unit
            state.page == KeyboardPage.NUMBER_PAD -> addNumberPad(TypingLayouts.numberPad(editor), editor)
            state.page == KeyboardPage.NUMBERS || state.page == KeyboardPage.SYMBOLS ->
                addSymbols(TypingLayouts.symbols(state.mode, state.page), editor)
            state.mode == KeyboardMode.CHINESE -> addChinesePlaceholder(editor)
            else -> addLetters(editor)
        }
        showShift(input.shift)
    }

    fun showShift(shift: Shift) {
        for ((key, letter) in letters) key.text = shift.letter(letter)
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
                    if (isCurrent()) input.lockShift()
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
                else -> addKey(textKey(","))
            }
            addKey(spaceKey(), 3f)
            addKey(textKey("."))
            if (editor.kind == EditorKind.URL) addKey(textKey(".com"), 1.1f)
            addKey(enterKey(editor), 1.5f)
        })
    }

    private fun addChinesePlaceholder(editor: KeyboardEditor) {
        addView(context.label(context.getString(R.string.keyboard_chinese_placeholder), 15f, context.brand.soft).apply {
            setPadding(context.dp(8), context.dp(12), context.dp(8), context.dp(12))
        })
        addView(context.row().apply {
            addKey(pageKey("?123", "Numbers and symbols", KeyboardPage.NUMBERS), 1.2f)
            addKey(textKey("，"))
            addKey(spaceKey(literal = true), 2.5f)
            addKey(textKey("。"))
            addKey(backspace(), 1.4f)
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
        val key = key(lower) { input.commit(input.shift.letter(lower), letter = true) }
        letters.add(key to lower)
        val accents = if (showAccents) when (letter) {
            'a' -> "áàâäãå"
            'e' -> "éèêë"
            'i' -> "íìîï"
            'o' -> "óòôöõ"
            'u' -> "úùûü"
            else -> ""
        } else ""
        popups.attach(key, {
            listOfNotNull(number?.toString()) + accents.map { input.shift.letter(it.toString()) }
        }) { option ->
            if (isCurrent()) input.commit(option, letter = option.first().isLetter())
        }
        return key
    }

    private fun key(text: String, action: () -> Unit) =
        context.control(text, context.brand.paper, context.brand.ink, context.brand.line) {
            if (isCurrent()) action()
        }.apply {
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
        })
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
