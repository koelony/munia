package dev.munia.android

import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import org.junit.Assert.*
import org.junit.Test

class HardwareTypingTest {
    private val keys = HardwareTyping()
    private val idle = HardwareTypingState(chinese = true, canToggle = true, composing = false, candidates = 0)
    private val composing = idle.copy(composing = true, candidates = 3)

    @Test fun printableLettersUseTheKeyboardLayoutAndPreserveCase() {
        assertEquals(HardwareAction.Insert("q"), down(KeyEvent.KEYCODE_A, idle, 'q'))
        assertEquals(HardwareAction.Insert("Z"), down(KeyEvent.KEYCODE_Z, composing, 'Z', shift = true))
        assertEquals(HardwareAction.Pass, down(KeyEvent.KEYCODE_E, composing, 'é'))
    }

    @Test fun spaceAndNumbersChooseInDisplayedOrder() {
        assertEquals(HardwareAction.Pick(0), down(KeyEvent.KEYCODE_SPACE, composing))
        assertEquals(HardwareAction.Pick(1), down(KeyEvent.KEYCODE_2, composing, '2'))
        assertEquals(HardwareAction.Pick(2), down(KeyEvent.KEYCODE_NUMPAD_3, composing, '3'))
        assertEquals(HardwareAction.Pass, down(KeyEvent.KEYCODE_4, composing, '4'))
        assertEquals(HardwareAction.Pass, down(KeyEvent.KEYCODE_1, composing, '!'))
        assertEquals(HardwareAction.LiteralWithSpace, down(KeyEvent.KEYCODE_SPACE, composing.copy(candidates = 0)))
        assertEquals(HardwareAction.Pass, down(KeyEvent.KEYCODE_1, idle, '1'))
        assertEquals(HardwareAction.Pass, down(KeyEvent.KEYCODE_SPACE, idle))
        assertEquals(HardwareAction.Pick(0), down(KeyEvent.KEYCODE_SPACE, idle.copy(candidates = 1)))
    }

    @Test fun escapeBackspaceAndEnterOperateOnActiveComposition() {
        assertEquals(HardwareAction.Cancel, down(KeyEvent.KEYCODE_ESCAPE, composing))
        assertEquals(HardwareAction.Backspace, down(KeyEvent.KEYCODE_DEL, composing))
        assertEquals(HardwareAction.Literal, down(KeyEvent.KEYCODE_ENTER, composing))
        assertEquals(HardwareAction.Literal, down(KeyEvent.KEYCODE_NUMPAD_ENTER, composing))
        for (code in listOf(KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_ENTER)) {
            assertEquals(HardwareAction.Pass, down(code, idle))
        }
    }

    @Test fun onlyShiftSpaceIsHandledInEnglishAndApplicationShortcutsPassThrough() {
        val english = idle.copy(chinese = false)
        assertEquals(HardwareAction.Pass, down(KeyEvent.KEYCODE_A, english, 'a'))
        assertEquals(HardwareAction.Pass, down(KeyEvent.KEYCODE_ENTER, english))
        assertEquals(HardwareAction.ToggleLanguage, down(KeyEvent.KEYCODE_SPACE, english, shift = true))
        assertEquals(HardwareAction.Pass, down(KeyEvent.KEYCODE_SPACE, english.copy(canToggle = false), shift = true))
        assertEquals(HardwareAction.Pass, down(KeyEvent.KEYCODE_SPACE, english, command = true, shift = true))
        assertEquals(HardwareAction.Pass, down(KeyEvent.KEYCODE_A, composing, 'a', command = true))
    }

    @Test fun aPrintablePassThroughOnlyFinalizesWithNoModifiers() {
        val punctuation = KeyEvent.KEYCODE_COMMA
        assertEquals(HardwareAction.PassAfterLiteral, down(punctuation, composing, ',', printing = true))
        assertEquals(HardwareAction.Pass, down(punctuation, composing, ',', command = true, printing = true))
        assertEquals(HardwareAction.Pass, down(punctuation, composing, '<', shift = true, printing = true))
        assertEquals(HardwareAction.Pass, down(punctuation, idle, ',', printing = true))
    }

    @Test fun repeatsStayWithTheHandledPressAndEditor() {
        assertEquals(HardwareAction.Pick(0), down(KeyEvent.KEYCODE_SPACE, composing))
        assertEquals(HardwareAction.Consume, down(KeyEvent.KEYCODE_SPACE, idle, repeat = true))
        assertTrue(keys.up(1, KeyEvent.KEYCODE_SPACE))
        assertFalse(keys.up(1, KeyEvent.KEYCODE_SPACE))
        assertEquals(HardwareAction.Insert("a"), down(KeyEvent.KEYCODE_A, idle, 'a'))
        assertEquals(HardwareAction.Insert("a"), down(KeyEvent.KEYCODE_A, composing, 'a', repeat = true))
        keys.editorChanged()
        assertEquals(HardwareAction.Consume, down(KeyEvent.KEYCODE_A, composing, 'a', repeat = true))
        assertTrue(keys.up(1, KeyEvent.KEYCODE_A))
        assertEquals(HardwareAction.Pass, down(KeyEvent.KEYCODE_A, composing, 'a', repeat = true))
        assertEquals(HardwareAction.Backspace, down(KeyEvent.KEYCODE_DEL, composing))
        assertEquals(HardwareAction.Consume, down(KeyEvent.KEYCODE_DEL, idle, repeat = true))
    }

    @Test fun aConsumedBackspaceRetainsOwnershipWhenTheEditorRejectsARepeat() {
        val press = HardwareStroke(1, KeyEvent.KEYCODE_DEL)
        val repeat = press.copy(repeat = true)
        assertEquals(HardwareAction.Backspace, keys.down(press, composing))
        assertTrue(keys.finishDown(press, handled = true))
        assertEquals(HardwareAction.Backspace, keys.down(repeat, composing))
        assertTrue(keys.finishDown(repeat, handled = false))
        assertEquals(HardwareAction.Consume, keys.down(repeat, idle))
        assertTrue(keys.up(press.deviceId, press.keyCode))
        assertEquals(HardwareAction.Pass, keys.down(repeat, idle))

        assertEquals(HardwareAction.Backspace, keys.down(press, composing))
        assertFalse(keys.finishDown(press, handled = false))
        assertFalse(keys.up(press.deviceId, press.keyCode))
    }

    @Test fun theToggleUsesTheLastEnabledChineseLayoutAndRespectsFieldGates() {
        val defaults = TypingSettings()
        val text = KeyboardEditor.from(InputType.TYPE_CLASS_TEXT, 0)
        val restored = KeyboardState.restore("ENGLISH", "CANGJIE", defaults)
        assertEquals(TypingLayout.CANGJIE, restored.start(text).hardwareLanguageTarget(defaults))
        val disabledCangjie = defaults.toggle(TypingLayout.CANGJIE)
        assertEquals(TypingLayout.JYUTPING, restored.start(text).hardwareLanguageTarget(disabledCangjie))
        val chinese = restored.start(text).select(TypingLayout.QUICK)
        assertEquals(TypingLayout.ENGLISH, chinese.hardwareLanguageTarget(defaults))
        assertNull(chinese.hardwareLanguageTarget(defaults.toggle(TypingLayout.ENGLISH)))
        val password = KeyboardEditor.from(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, 0)
        assertNull(restored.start(password).hardwareLanguageTarget(defaults))
        val private = KeyboardEditor.from(InputType.TYPE_CLASS_TEXT, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        assertEquals(TypingLayout.CANGJIE, restored.start(private).hardwareLanguageTarget(defaults))
        assertFalse(private.allowsLearning(optIn = true, privateTyping = false))
    }

    private fun down(
        code: Int, state: HardwareTypingState, char: Char? = null, shift: Boolean = false,
        command: Boolean = false, repeat: Boolean = false, printing: Boolean = false,
    ) = keys.down(HardwareStroke(1, code, char?.code ?: 0, shift, command, repeat, printing), state)
}
