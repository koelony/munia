package dev.munia.android

internal data class SymbolLayout(val rows: List<List<String>>, val otherPage: KeyboardPage)

internal data class NumberPadLayout(
    val bottomRow: List<String>,
    val extraKey: String? = null,
) {
    val rows get() = digits + listOf(bottomRow)

    private companion object {
        val digits = listOf("123", "456", "789").map { row -> row.map(Char::toString) }
    }
}

internal object TypingLayouts {
    private val digits = "1234567890".map(Char::toString)
    private val englishCommon = listOf(
        digits,
        listOf("@", "#", "$", "%", "&", "-", "+", "(", ")", "/"),
        listOf("*", "\"", "'", ":", ";", "!", "?", ",", "."),
    )
    private val englishMore = listOf(
        listOf("~", "`", "|", "^", "_", "=", "{", "}", "[", "]"),
        listOf("<", ">", "\\", "*", "+", "%", "&", "#", "@"),
        listOf("\"", "'", ":", ";", "!", "?", ",", "."),
    )
    private val chineseCommon = listOf(
        digits,
        listOf("，", "。", "？", "！", "：", "；", "、", "（", "）"),
        listOf("「", "」", "『", "』", "……", "——", "《", "》"),
    )
    private val chineseMore = listOf(
        listOf("HK$", "¥", "°C", "$", "%", "&", "@", "#"),
        listOf("/", "-", "+", "*", "(", ")", "[", "]", "\\"),
        listOf(",", ".", "?", "!", ":", ";", "<", ">", "="),
    )

    fun symbols(mode: KeyboardMode, page: KeyboardPage): SymbolLayout {
        val chinese = mode == KeyboardMode.CHINESE
        return when (page) {
            KeyboardPage.NUMBERS -> SymbolLayout(
                if (chinese) chineseCommon else englishCommon, KeyboardPage.SYMBOLS,
            )
            KeyboardPage.SYMBOLS -> SymbolLayout(
                if (chinese) chineseMore else englishMore, KeyboardPage.NUMBERS,
            )
            else -> error("Symbol layout requires a symbol page")
        }
    }

    fun numberPad(editor: KeyboardEditor): NumberPadLayout = when (editor.kind) {
        EditorKind.PHONE -> NumberPadLayout(listOf("*", "0", "#"), extraKey = "+")
        EditorKind.NUMBER -> NumberPadLayout(listOf(
            if ('-' in editor.numericExtras) "-" else "",
            "0",
            if ('.' in editor.numericExtras) "." else "",
        ))
        else -> NumberPadLayout(listOf("0") + editor.numericExtras.map(Char::toString))
    }
}
