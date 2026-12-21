package dev.munia.android

internal enum class OnboardingStep(val number: Int) {
    MICROPHONE(1), CLOUD(2), HOST(2), DIRECT(2), INPUT(3), ACCESS(3),
    TALK(3), GESTURES(3), MOVE(3), TROUBLE(3), BUBBLE_SETTINGS(3), KEYBOARD(3), KEYBOARD_GUIDE(3), DONE(3),
}

/** The navigation path and choices survive a trip to Android settings or process recreation. */
internal class OnboardingFlow(
    private val cloudAvailable: Boolean,
    private val bubbleAvailable: Boolean,
    path: List<OnboardingStep> = emptyList(),
    bubble: Boolean = false,
    keyboard: Boolean = false,
) {
    private val history = path.filter { (cloudAvailable || it !in cloudSteps) && (bubbleAvailable || it !in bubbleSteps) }
        .ifEmpty { listOf(OnboardingStep.MICROPHONE) }.toMutableList()
    val path: List<OnboardingStep> get() = history.toList()
    val step: OnboardingStep get() = history.last()
    var bubble = bubble && bubbleAvailable
        private set
    var keyboard = keyboard
        private set

    fun microphoneGranted() {
        if (step == OnboardingStep.MICROPHONE) openConnection()
    }

    fun openConnection() = go(if (cloudAvailable) OnboardingStep.CLOUD else OnboardingStep.DIRECT)

    fun signedIn() {
        if (step == OnboardingStep.CLOUD && cloudAvailable) go(OnboardingStep.HOST)
    }

    fun connectedOrSkipped() {
        if (step !in connectionSteps) return
        val done = history.indexOfLast { it == OnboardingStep.DONE }
        if (done >= 0) history.subList(done + 1, history.size).clear()
        else go(OnboardingStep.INPUT)
    }

    fun chooseInputs(bubble: Boolean = this.bubble, keyboard: Boolean = this.keyboard) {
        if (step != OnboardingStep.INPUT) return
        this.bubble = bubbleAvailable && bubble
        this.keyboard = keyboard
    }

    fun continueInputs(hasAccess: Boolean) {
        if (step != OnboardingStep.INPUT || !(bubble || keyboard)) return
        go(when {
            bubble && hasAccess -> OnboardingStep.TALK
            bubble -> OnboardingStep.ACCESS
            else -> OnboardingStep.KEYBOARD
        })
    }

    fun skipInputs() {
        if (step == OnboardingStep.INPUT) {
            chooseInputs(false, false)
            go(OnboardingStep.DONE)
        }
    }

    fun accessibilityGranted() {
        if (step == OnboardingStep.ACCESS) go(OnboardingStep.TALK)
    }

    /**
     * "Not now" on the Accessibility disclosure: drops the bubble and goes on with the keyboard, if chosen,
     * or to the end. Back returns to the input choice, where the bubble can be chosen again.
     */
    fun declineAccessibility() {
        if (step != OnboardingStep.ACCESS) return
        bubble = false
        history.removeAt(history.lastIndex)
        go(if (keyboard) OnboardingStep.KEYBOARD else OnboardingStep.DONE)
    }

    fun advance() {
        go(when (step) {
            OnboardingStep.CLOUD, OnboardingStep.HOST -> OnboardingStep.DIRECT
            OnboardingStep.TALK -> OnboardingStep.GESTURES
            OnboardingStep.GESTURES -> OnboardingStep.MOVE
            OnboardingStep.MOVE -> OnboardingStep.TROUBLE
            OnboardingStep.TROUBLE -> OnboardingStep.BUBBLE_SETTINGS
            OnboardingStep.BUBBLE_SETTINGS -> if (keyboard) OnboardingStep.KEYBOARD else OnboardingStep.DONE
            OnboardingStep.KEYBOARD -> OnboardingStep.KEYBOARD_GUIDE
            OnboardingStep.KEYBOARD_GUIDE -> OnboardingStep.DONE
            else -> return
        })
    }

    fun skipGuide() {
        when (step) {
            OnboardingStep.TALK, OnboardingStep.GESTURES, OnboardingStep.MOVE, OnboardingStep.TROUBLE -> go(OnboardingStep.BUBBLE_SETTINGS)
            OnboardingStep.KEYBOARD, OnboardingStep.KEYBOARD_GUIDE -> go(OnboardingStep.DONE)
            else -> Unit
        }
    }

    fun back(): Boolean {
        if (history.size == 1) return false
        history.removeAt(history.lastIndex)
        return true
    }

    private fun go(next: OnboardingStep) {
        if (step != next) history.add(next)
    }

    private companion object {
        val cloudSteps = setOf(OnboardingStep.CLOUD, OnboardingStep.HOST)
        val connectionSteps = cloudSteps + OnboardingStep.DIRECT
        val bubbleSteps = setOf(OnboardingStep.ACCESS, OnboardingStep.TALK,
            OnboardingStep.GESTURES, OnboardingStep.MOVE, OnboardingStep.TROUBLE, OnboardingStep.BUBBLE_SETTINGS)
    }
}
