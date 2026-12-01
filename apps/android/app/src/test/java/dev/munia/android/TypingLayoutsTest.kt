package dev.munia.android

import android.text.InputType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TypingLayoutsTest {
    @Test fun englishNumbersAndSymbolsHaveDigitsAndAsciiKeys() {
        val numbers = TypingLayouts.symbols(KeyboardMode.ENGLISH, KeyboardPage.NUMBERS)
        val symbols = TypingLayouts.symbols(KeyboardMode.ENGLISH, numbers.otherPage)
        assertEquals("1234567890", numbers.rows.first().joinToString(""))
        assertEquals(KeyboardPage.SYMBOLS, numbers.otherPage)
        assertEquals(KeyboardPage.NUMBERS, symbols.otherPage)
        assertTrue(numbers.rows.flatten().containsAll(listOf("@", "#", "$", "-", "+", "/")))
        assertTrue(symbols.rows.flatten().containsAll(listOf("=", "\\", "<", "{", "}")))
        assertTrue((numbers.rows + symbols.rows).flatten().all { key -> key.all { it in ' '..'~' } })
    }

    @Test fun chinesePagesHaveFullWidthMarksHongKongSymbolsAndAsciiAlternates() {
        val numbers = TypingLayouts.symbols(KeyboardMode.CHINESE, KeyboardPage.NUMBERS)
        val symbols = TypingLayouts.symbols(KeyboardMode.CHINESE, numbers.otherPage)
        assertEquals("1234567890", numbers.rows.first().joinToString(""))
        assertTrue(numbers.rows.flatten().containsAll(
            listOf("，", "。", "？", "！", "：", "；", "「", "」", "『", "』", "、", "……", "——", "（", "）"),
        ))
        assertTrue(symbols.rows.flatten().containsAll(listOf("HK$", "¥", "°C", ",", ".", "?", "!", ";", ":")))
    }

    @Test fun symbolPagesKeepLayoutAndRestoreLettersInTheNextField() {
        val editor = KeyboardEditor.from(InputType.TYPE_CLASS_TEXT, 0)
        val original = KeyboardState.restore(KeyboardMode.CHINESE.name).start(editor)
        val numbers = original.showPage(KeyboardPage.NUMBERS)
        val more = numbers.showPage(KeyboardPage.SYMBOLS)
        assertEquals(KeyboardMode.CHINESE, more.mode)
        assertEquals(KeyboardMode.CHINESE, more.lastManualMode)
        assertEquals(KeyboardPage.SYMBOLS, more.page)
        assertEquals(original, more.showPage(KeyboardPage.LETTERS))
        assertEquals(original, more.start(editor))
        assertEquals(more, more.select(KeyboardMode.VOICE).returnToTyping())
    }

    @Test fun protectedAndNumericFieldsKeepTheirAllowedPages() {
        val restored = KeyboardState.restore(KeyboardMode.CHINESE.name)
        val password = restored.start(KeyboardEditor.from(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, 0,
        )).showPage(KeyboardPage.NUMBERS)
        assertEquals(KeyboardMode.ENGLISH, password.mode)
        assertEquals(KeyboardPage.NUMBERS, password.page)
        assertSame(password, password.select(KeyboardMode.VOICE))
        assertSame(password, password.select(KeyboardMode.CHINESE))
        val number = password.start(KeyboardEditor.from(InputType.TYPE_CLASS_NUMBER, 0))
        assertEquals(KeyboardPage.NUMBER_PAD, number.page)
        assertSame(number, number.showPage(KeyboardPage.NUMBERS))
        assertSame(number, number.showPage(KeyboardPage.LETTERS))
    }

    @Test fun phonePadHasStandardOrderAndAllDialCharacters() {
        val editor = KeyboardEditor.from(InputType.TYPE_CLASS_PHONE, 0)
        val pad = TypingLayouts.numberPad(editor)
        assertEquals(listOf(
            listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("*", "0", "#"),
        ), pad.rows)
        assertEquals("+", pad.extraKey)
    }

    @Test fun numericPadOffersOnlyDeclaredSignAndDecimalKeys() {
        fun keys(flags: Int) =
            TypingLayouts.numberPad(KeyboardEditor.from(InputType.TYPE_CLASS_NUMBER or flags, 0)).bottomRow
        val signed = InputType.TYPE_NUMBER_FLAG_SIGNED
        val decimal = InputType.TYPE_NUMBER_FLAG_DECIMAL
        assertEquals(listOf("", "0", ""), keys(0))
        assertEquals(listOf("-", "0", ""), keys(signed))
        assertEquals(listOf("", "0", "."), keys(decimal))
        assertEquals(listOf("-", "0", "."), keys(signed or decimal))
        assertEquals(listOf("", "0", ""), keys(InputType.TYPE_NUMBER_VARIATION_PASSWORD or signed or decimal))
    }
}
