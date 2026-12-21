package dev.munia.android

internal enum class KeyboardGuideStep(val title: String, val help: String) {
    ENABLE("Enable Munia Keyboard", "Allow Munia in Android’s keyboard settings."),
    TAP("Tap the practice field below", "Your current keyboard will open."),
    SWITCH("Switch to Munia Keyboard", "Use the keyboard switcher or hold the globe key."),
    SPEAK("Tap Dictate and speak", "Choose Koelony Cloud or a paired device. On a paired device, enable AI polish for polished dictation and translation."),
    FINISHED("You’re ready: use Munia Keyboard in any app", ""),
}

internal class KeyboardGuideFlow(enabled: Boolean, restored: KeyboardGuideStep? = null) {
    private var first = if (enabled) KeyboardGuideStep.TAP else KeyboardGuideStep.ENABLE
    var step = restored?.takeIf { enabled && it >= first } ?: first
        private set
    private var reviewing = false
    val total get() = KeyboardGuideStep.FINISHED.ordinal - first.ordinal
    val number get() = step.ordinal - first.ordinal + 1
    val canGoBack get() = step.ordinal > first.ordinal

    fun detected(enabled: Boolean, focused: Boolean, muniaUp: Boolean, arrived: Boolean): Boolean {
        val done = when (step) {
            KeyboardGuideStep.ENABLE -> enabled
            KeyboardGuideStep.TAP -> focused
            KeyboardGuideStep.SWITCH -> muniaUp
            KeyboardGuideStep.SPEAK -> arrived
            KeyboardGuideStep.FINISHED -> false
        }
        if (!done) reviewing = false
        return done && !reviewing
    }

    fun next(enabled: Boolean) {
        if (step == KeyboardGuideStep.FINISHED) return
        if (enabled) first = KeyboardGuideStep.TAP
        step = KeyboardGuideStep.entries[step.ordinal + 1]
        reviewing = false
    }

    fun back() {
        if (!canGoBack) return
        step = KeyboardGuideStep.entries[step.ordinal - 1]
        reviewing = true
    }
}
