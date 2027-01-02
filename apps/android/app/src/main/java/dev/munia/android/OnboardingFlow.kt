package dev.munia.android

internal enum class OnboardingStep(val number: Int) {
    MICROPHONE(1), CLOUD(2), HOST(2), DIRECT(2), ACCESS(3),
    TALK(3), HOLD(3), GESTURES(3), MOVE(3), TROUBLE(3), BUBBLE_SETTINGS(3), DONE(3),
}

internal val bubbleGuideSteps = listOf(
    OnboardingStep.TALK, OnboardingStep.HOLD, OnboardingStep.GESTURES, OnboardingStep.MOVE, OnboardingStep.TROUBLE,
)

/** Bubble guide pages opened from Home, outside onboarding. */
internal data class HomeGuide(val complete: Boolean, val page: Int = 0) {
    val steps get() = if (complete) bubbleGuideSteps else listOf(OnboardingStep.HOLD)
    val step get() = steps[page]
    val isLast get() = page == steps.lastIndex

    fun next() = if (isLast) null else copy(page = page + 1)
    fun previous() = if (page == 0) null else copy(page = page - 1)
}

/** The navigation path survives a trip to Android settings or process recreation. */
internal class OnboardingFlow(
    private val cloudAvailable: Boolean,
    path: List<OnboardingStep> = emptyList(),
) {
    private val history = path.filter { cloudAvailable || it !in cloudOnlySteps }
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
            !cloudAvailable -> OnboardingStep.DONE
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
            in bubbleGuideSteps -> bubbleGuideSteps.getOrNull(bubbleGuideSteps.indexOf(step) + 1)
                ?: OnboardingStep.BUBBLE_SETTINGS
            OnboardingStep.BUBBLE_SETTINGS -> OnboardingStep.DONE
            else -> return
        })
    }

    fun skipGuide() {
        if (step in bubbleGuideSteps) go(OnboardingStep.BUBBLE_SETTINGS)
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
        val cloudOnlySteps = cloudSteps + bubbleGuideSteps + OnboardingStep.ACCESS + OnboardingStep.BUBBLE_SETTINGS
    }
}
