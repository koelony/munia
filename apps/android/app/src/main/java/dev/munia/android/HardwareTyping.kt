package dev.munia.android

import android.view.KeyEvent

internal data class HardwareStroke(
    val deviceId: Int,
    val keyCode: Int,
    val unicode: Int = 0,
    val shift: Boolean = false,
    val commandModifier: Boolean = false,
    val repeat: Boolean = false,
    val printing: Boolean = false,
)

internal data class HardwareTypingState(
    val chinese: Boolean,
    val canToggle: Boolean,
    val composing: Boolean,
    val candidates: Int,
)

internal sealed interface HardwareAction {
    data object Pass : HardwareAction
    data object PassAfterLiteral : HardwareAction
    data object Consume : HardwareAction
    data object ToggleLanguage : HardwareAction
    data object Cancel : HardwareAction
    data object Backspace : HardwareAction
    data object Literal : HardwareAction
    data object LiteralWithSpace : HardwareAction
    data class Insert(val text: String) : HardwareAction
    data class Pick(val index: Int) : HardwareAction
}

/** Discrete shortcuts fire once per press. Repeating edits stay in their original editor. */
internal class HardwareTyping {
    private data class Held(val editor: Long, val canRepeat: Boolean)
    private val held = mutableMapOf<Pair<Int, Int>, Held>()
    private var editor = 0L

    fun editorChanged() { editor++ }

    fun down(stroke: HardwareStroke, state: HardwareTypingState): HardwareAction {
        val key = stroke.deviceId to stroke.keyCode
        if (stroke.repeat) {
            val original = held[key] ?: return HardwareAction.Pass
            if (original.editor != editor || !original.canRepeat) return HardwareAction.Consume
            return when (val action = map(stroke, state)) {
                is HardwareAction.Insert, HardwareAction.Backspace -> action
                else -> HardwareAction.Consume
            }
        }
        held.remove(key)
        val action = map(stroke, state)
        if (action != HardwareAction.Pass && action != HardwareAction.PassAfterLiteral) held[key] = Held(
            editor, action is HardwareAction.Insert || action == HardwareAction.Backspace,
        )
        return action
    }

    fun up(deviceId: Int, keyCode: Int) = held.remove(deviceId to keyCode) != null

    fun owns(deviceId: Int, keyCode: Int) = deviceId to keyCode in held

    fun finishDown(stroke: HardwareStroke, handled: Boolean): Boolean {
        if (handled || stroke.repeat && owns(stroke.deviceId, stroke.keyCode)) return true
        up(stroke.deviceId, stroke.keyCode)
        return false
    }

    private fun map(stroke: HardwareStroke, state: HardwareTypingState): HardwareAction {
        if (stroke.commandModifier) return HardwareAction.Pass
        if (stroke.keyCode == KeyEvent.KEYCODE_SPACE && stroke.shift) {
            return if (state.canToggle) HardwareAction.ToggleLanguage else HardwareAction.Pass
        }
        if (!state.chinese) return HardwareAction.Pass

        val character = stroke.unicode
        if (character in 'a'.code..'z'.code || character in 'A'.code..'Z'.code) {
            return HardwareAction.Insert(character.toChar().toString())
        }
        val displayedNumber = (character - '1'.code).takeIf { it in 0..8 }
        val number = displayedNumber ?: if (character == 0 && !stroke.shift &&
            stroke.keyCode in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9
        ) stroke.keyCode - KeyEvent.KEYCODE_1 else null
        if (number != null && number < state.candidates) return HardwareAction.Pick(number)
        if (stroke.shift) return HardwareAction.Pass
        return when (stroke.keyCode) {
            KeyEvent.KEYCODE_SPACE -> when {
                state.candidates > 0 -> HardwareAction.Pick(0)
                state.composing -> HardwareAction.LiteralWithSpace
                else -> HardwareAction.Pass
            }
            KeyEvent.KEYCODE_ESCAPE -> if (state.composing || state.candidates > 0) HardwareAction.Cancel else HardwareAction.Pass
            KeyEvent.KEYCODE_DEL -> if (state.composing) HardwareAction.Backspace else HardwareAction.Pass
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
                if (state.composing) HardwareAction.Literal else HardwareAction.Pass
            else -> if (state.composing && stroke.printing) HardwareAction.PassAfterLiteral else HardwareAction.Pass
        }
    }
}

internal fun KeyboardState.hardwareLanguageTarget(settings: TypingSettings): TypingLayout? {
    if (editor?.canChooseManualLayout != true || mode == KeyboardMode.VOICE ||
        TypingLayout.ENGLISH !in settings.enabled
    ) return null
    val chinese = settings.ordered.filter { it.chinese != null }
    if (chinese.isEmpty()) return null
    if (mode == KeyboardMode.CHINESE) return TypingLayout.ENGLISH
    return chinese.firstOrNull { it.chinese == chineseLayout } ?: chinese.first()
}
