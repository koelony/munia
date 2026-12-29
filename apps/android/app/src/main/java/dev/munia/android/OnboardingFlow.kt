package dev.munia.android

internal enum class OnboardingStep(val number: Int) {
    MICROPHONE(1), CLOUD(2), HOST(2), DIRECT(2), ACCESS(3),
    TALK(3), GESTURES(3), MOVE(3), TROUBLE(3), BUBBLE_SETTINGS(3), DONE(3),
}

/** The navigation path survives a trip to Android settings or process recreation. */
internal class OnboardingFlow(
    private val cloudAvailable: Boolean,
    private val bubbleAvailable: Boolean,
    path: List<OnboardingStep> = emptyList(),
) {
    private val history = path.filter { (cloudAvailable || it !in cloudSteps) && (bubbleAvailable || it !in bubbleSteps) }
        .ifEmpty { listOf(OnboardingStep.MICROPHONE) }.toMutableList()
    val path: List<OnboardingStep> get() = history.toList()
    val step: OnboardingStep get() = history.last()

    fun microphoneGranted() {
        if (step == OnboardingStep.MICROPHONE) openConnection()
    }

    fun openConnection() = go(if (cloudAvailable) OnboardingStep.CLOUD else OnboardingStep.DIRECT)

    fun signedIn() {
        if (step == OnboardingStep.CLOUD && cloudAvailable) go(OnboardingStep.HOST)
    }

    /** Goes on to the bubble. [hasAccess]: Android already lets Munia show it, so nothing is asked. */
    fun connectedOrSkipped(hasAccess: Boolean) {
        if (step !in connectionSteps) return
        val done = history.indexOfLast { it == OnboardingStep.DONE }
        if (done >= 0) history.subList(done + 1, history.size).clear()
        else go(when {
            !bubbleAvailable -> OnboardingStep.DONE
            hasAccess -> OnboardingStep.TALK
            else -> OnboardingStep.ACCESS
        })
    }

    fun accessibilityGranted() {
        if (step == OnboardingStep.ACCESS) go(OnboardingStep.TALK)
    }

    /** "Not now" on the Accessibility disclosure. Back returns to the disclosure. */
    fun declineAccessibility() {
        if (step == OnboardingStep.ACCESS) go(OnboardingStep.DONE)
    }

    fun advance() {
        go(when (step) {
            OnboardingStep.CLOUD, OnboardingStep.HOST -> OnboardingStep.DIRECT
            OnboardingStep.TALK -> OnboardingStep.GESTURES
            OnboardingStep.GESTURES -> OnboardingStep.MOVE
            OnboardingStep.MOVE -> OnboardingStep.TROUBLE
            OnboardingStep.TROUBLE -> OnboardingStep.BUBBLE_SETTINGS
            OnboardingStep.BUBBLE_SETTINGS -> OnboardingStep.DONE
            else -> return
        })
    }

    fun skipGuide() {
        when (step) {
            OnboardingStep.TALK, OnboardingStep.GESTURES, OnboardingStep.MOVE, OnboardingStep.TROUBLE -> go(OnboardingStep.BUBBLE_SETTINGS)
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
