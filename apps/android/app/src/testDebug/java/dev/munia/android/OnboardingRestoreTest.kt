package dev.munia.android

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OnboardingRestoreTest {
    private val app = RuntimeEnvironment.getApplication()

    private fun restored(path: String): OnboardingStep {
        app.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putString("path", path)
            .putBoolean("bubble", false).putBoolean("keyboard", true).commit()
        return OnboardingPreferences(app).restore(cloud = true, bubble = true).step
    }

    @Test fun holdRestoresByNameAndOlderProgressKeepsItsPlace() {
        val prefs = OnboardingPreferences(app)
        val flow = OnboardingFlow(true, true, listOf(OnboardingStep.DIRECT, OnboardingStep.TALK))
        flow.advance()
        prefs.save(flow)
        val resumed = prefs.restore(cloud = true, bubble = true)
        assertEquals(OnboardingStep.HOLD, resumed.step)
        resumed.advance()
        assertEquals(OnboardingStep.GESTURES, resumed.step)
        assertEquals(OnboardingStep.GESTURES, restored("MICROPHONE,DIRECT,TALK,GESTURES"))
    }

    /** Earlier versions had steps to choose between the bubble and Munia Keyboard, and to set the keyboard up. */
    @Test fun setupThatStoppedAtARemovedStepResumesAtTheOneBefore() {
        assertEquals(OnboardingStep.HOST, restored("MICROPHONE,CLOUD,HOST,INPUT"))
        assertEquals(OnboardingStep.DIRECT, restored("MICROPHONE,DIRECT,INPUT,KEYBOARD,KEYBOARD_GUIDE"))
        assertEquals(OnboardingStep.BUBBLE_SETTINGS, restored("MICROPHONE,DIRECT,INPUT,TALK,BUBBLE_SETTINGS,KEYBOARD"))
        assertEquals(OnboardingStep.MICROPHONE, restored("INPUT"))
    }
}
