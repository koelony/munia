package dev.munia.android

import android.content.Context
import android.view.View
import android.widget.LinearLayout

internal fun Context.typingKeyboard(
    state: KeyboardState,
    insert: (String) -> Unit,
    delete: () -> Unit,
    deleteWord: () -> Unit,
    enter: () -> Unit,
): View = column().apply {
    val editor = state.editor
    when {
        editor?.canEdit != true -> Unit
        state.mode == KeyboardMode.CHINESE -> {
            addView(label(getString(R.string.keyboard_chinese_placeholder), 15f, brand.soft).apply {
                setPadding(dp(8), dp(12), dp(8), dp(12))
            })
        }
        state.page == KeyboardPage.NUMBER_PAD -> {
            for (digits in listOf("123", "456", "789", editor.numericExtras + "0")) {
                addView(characterRow(digits, insert))
                gap(4)
            }
            addView(row().apply {
                addKey(BackspaceKey(context, delete, delete))
                addKey(key("↵", enter).apply { contentDescription = getString(R.string.keyboard_enter) })
            })
        }
        else -> {
            val rows = if (editor.kind == EditorKind.ADDRESS) listOf("qwertyuiop", "asdfghjkl", "zxcvbnm@/")
                else listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
            for (letters in rows) {
                addView(characterRow(letters, insert))
                gap(4)
            }
            addView(row().apply {
                addKey(key(".", { insert(".") }))
                addKey(key(getString(R.string.keyboard_space), { insert(" ") }), 3f)
                addKey(BackspaceKey(context, delete, if (editor.canDeleteWord) deleteWord else delete))
                addKey(key("↵", enter).apply { contentDescription = getString(R.string.keyboard_enter) })
            })
        }
    }
}

private fun Context.characterRow(characters: String, insert: (String) -> Unit) = row().apply {
    for (character in characters) {
        val text = character.toString()
        addKey(key(text) { insert(text) })
    }
}

private fun Context.key(text: String, action: () -> Unit) =
    control(text, brand.paper, brand.ink, brand.line, action).apply {
        setPadding(0, 0, 0, 0)
        isSingleLine = true
    }

private fun LinearLayout.addKey(view: View, weight: Float = 1f) {
    addView(view, LinearLayout.LayoutParams(0, context.dp(MIN_TOUCH_DP), weight).apply {
        if (childCount > 0) marginStart = context.dp(3)
    })
}
