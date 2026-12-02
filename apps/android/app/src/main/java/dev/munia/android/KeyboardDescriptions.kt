package dev.munia.android

internal object KeyboardDescriptions {
    fun radical(radical: Char, letter: String) = "$radical, ${letter.uppercase()}"

    fun letter(letter: String, secondary: String?) =
        if (secondary == null) letter else "$letter, secondary ${symbol(secondary)}"

    fun candidate(text: String, index: Int, total: Int) = "$text, candidate ${index + 1} of $total"

    fun composition(display: String) = "Composing $display"

    fun shift(shift: Shift) = when (shift) {
        Shift.LOWER -> "Shift off"
        Shift.AUTO -> "Automatic Shift"
        Shift.ONE_SHOT -> "Shift on for the next letter"
        Shift.LOCKED -> "Caps Lock on"
    }

    fun symbol(text: String) = when (text) {
        "," -> "Comma"
        "，" -> "Full-width comma"
        "." -> "Period"
        "。" -> "Ideographic period"
        "?" -> "Question mark"
        "？" -> "Full-width question mark"
        "!" -> "Exclamation mark"
        "！" -> "Full-width exclamation mark"
        ":" -> "Colon"
        "：" -> "Full-width colon"
        ";" -> "Semicolon"
        "；" -> "Full-width semicolon"
        "(" -> "Open parenthesis"
        "（" -> "Full-width open parenthesis"
        ")" -> "Close parenthesis"
        "）" -> "Full-width close parenthesis"
        "[" -> "Open bracket"
        "]" -> "Close bracket"
        "{" -> "Open brace"
        "}" -> "Close brace"
        "「", "『" -> "Open corner quote $text"
        "」", "』" -> "Close corner quote $text"
        "《" -> "Open book title mark"
        "》" -> "Close book title mark"
        "、" -> "Enumeration comma"
        "…", "……" -> "Chinese ellipsis"
        "—" -> "Em dash"
        "——" -> "Double em dash"
        ".com" -> "Dot com"
        "/" -> "Slash"
        "\\" -> "Backslash"
        "@" -> "At sign"
        "#" -> "Number sign"
        "\$" -> "Dollar sign"
        "HK\$" -> "Hong Kong dollars"
        "¥" -> "Yen or yuan"
        "°C" -> "Degrees Celsius"
        "%" -> "Percent"
        "&" -> "Ampersand"
        "-" -> "Hyphen or minus"
        "+" -> "Plus"
        "*" -> "Asterisk"
        "\"" -> "Double quote"
        "'" -> "Apostrophe"
        "~" -> "Tilde"
        "～" -> "Full-width tilde"
        "`" -> "Backtick"
        "|" -> "Vertical bar"
        "^" -> "Caret"
        "_" -> "Underscore"
        "=" -> "Equals"
        "<" -> "Less than"
        ">" -> "Greater than"
        else -> text
    }
}

internal fun cantonesePrefix(description: String, length: Int): CharSequence =
    android.text.SpannableString(description).apply {
        setSpan(android.text.style.LocaleSpan(java.util.Locale.forLanguageTag("yue-Hant-HK")),
            0, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

internal fun footerKeyWidth(screenWidthDp: Int, count: Int): Int =
    ((screenWidthDp - 28 - 3 * (count - 1)) / count).coerceIn(1, MIN_TOUCH_DP)
