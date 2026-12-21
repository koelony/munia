package dev.munia.android

import dev.munia.android.OnboardingStep.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingFlowTest {
    @Test fun cloudHostSelectionAndBackUseTheVisitedPath() {
        val flow = OnboardingFlow(cloudAvailable = true, bubbleAvailable = true)
        assertEquals(MICROPHONE, flow.step)
        assertFalse(flow.back())
        flow.microphoneGranted()
        flow.signedIn()
        assertEquals(HOST, flow.step)
        flow.connectedOrSkipped()
        assertEquals(INPUT, flow.step)
        assertTrue(flow.back())
        assertEquals(HOST, flow.step)
        flow.advance()
        assertEquals(DIRECT, flow.step)
        flow.connectedOrSkipped()
        assertEquals(INPUT, flow.step)
        flow.back()
        assertEquals(DIRECT, flow.step)
    }

    @Test fun existingConnectionCanContinueFromCloudAndPreserveSelectedInputs() {
        val flow = OnboardingFlow(true, true, bubble = true, keyboard = true)
        flow.microphoneGranted()
        flow.connectedOrSkipped()
        assertEquals(INPUT, flow.step)
        assertTrue(flow.bubble)
        assertTrue(flow.keyboard)
        flow.back()
        assertEquals(CLOUD, flow.step)
        flow.back()
        assertEquals(MICROPHONE, flow.step)
    }

    @Test fun bothInputsResumeAtPermissionThenVisitBubbleAndKeyboardInOrder() {
        val flow = OnboardingFlow(true, true, listOf(MICROPHONE, CLOUD, DIRECT, INPUT))
        flow.chooseInputs(bubble = true, keyboard = true)
        flow.continueInputs(hasAccess = false)
        assertEquals(ACCESS, flow.step)
        val resumed = OnboardingFlow(true, true, flow.path, flow.bubble, flow.keyboard)
        assertEquals(ACCESS, resumed.step)
        resumed.accessibilityGranted()
        for (step in listOf(TALK, GESTURES, MOVE, TROUBLE, BUBBLE_SETTINGS, KEYBOARD, KEYBOARD_GUIDE, DONE)) {
            assertEquals(step, resumed.step)
            resumed.advance()
        }
        assertTrue(resumed.back())
        assertEquals(KEYBOARD_GUIDE, resumed.step)
    }

    @Test fun bubbleOnlyCanSkipItsGuideAndFinishAfterSettings() {
        val flow = OnboardingFlow(true, true, listOf(INPUT))
        flow.chooseInputs(bubble = true)
        flow.continueInputs(hasAccess = true)
        assertEquals(TALK, flow.step)
        flow.skipGuide()
        assertEquals(BUBBLE_SETTINGS, flow.step)
        flow.advance()
        assertEquals(DONE, flow.step)
    }

    @Test fun flagsSkipCloudAndRemoveBubbleChoicesAndRestoredSteps() {
        val flow = OnboardingFlow(false, false, listOf(MICROPHONE, CLOUD, HOST, INPUT, ACCESS, TALK), bubble = true)
        assertEquals(INPUT, flow.step)
        assertFalse(flow.bubble)
        flow.chooseInputs(bubble = true, keyboard = true)
        flow.continueInputs(hasAccess = true)
        assertEquals(KEYBOARD, flow.step)
        flow.skipGuide()
        assertEquals(DONE, flow.step)
        val firstRun = OnboardingFlow(false, false)
        firstRun.microphoneGranted()
        assertEquals(DIRECT, firstRun.step)
    }

    @Test fun unconnectedUsersCanSkipInputsOrConnectFromTheSummary() {
        val flow = OnboardingFlow(true, true, listOf(MICROPHONE, DIRECT))
        flow.connectedOrSkipped()
        flow.continueInputs(hasAccess = false)
        assertEquals(INPUT, flow.step)
        flow.skipInputs()
        assertEquals(DONE, flow.step)
        flow.openConnection()
        flow.signedIn()
        flow.connectedOrSkipped()
        assertEquals(DONE, flow.step)
        assertTrue(flow.back())
        assertEquals(INPUT, flow.step)
    }

    @Test fun notNowOnAccessibilityKeepsTheKeyboardAndCanChooseTheBubbleAgain() {
        val flow = OnboardingFlow(true, true, listOf(MICROPHONE, DIRECT, INPUT))
        flow.chooseInputs(bubble = true, keyboard = true)
        flow.continueInputs(hasAccess = false)
        assertEquals(ACCESS, flow.step)
        flow.declineAccessibility()
        assertEquals(KEYBOARD, flow.step)
        assertFalse(flow.bubble)
        assertTrue(flow.keyboard)
        assertFalse(ACCESS in flow.path)
        // A restart from saved progress stays past the disclosure.
        val resumed = OnboardingFlow(true, true, flow.path, flow.bubble, flow.keyboard)
        assertEquals(KEYBOARD, resumed.step)
        resumed.advance()
        resumed.advance()
        assertEquals(DONE, resumed.step)
        assertTrue(resumed.back())
        assertTrue(resumed.back())
        assertTrue(resumed.back())
        assertEquals(INPUT, resumed.step)
        resumed.chooseInputs(bubble = true)
        resumed.continueInputs(hasAccess = false)
        assertEquals(ACCESS, resumed.step)
    }

    @Test fun notNowWithOnlyTheBubbleFinishesOnboarding() {
        val flow = OnboardingFlow(true, true, listOf(MICROPHONE, DIRECT, INPUT))
        flow.chooseInputs(bubble = true)
        flow.continueInputs(hasAccess = false)
        flow.declineAccessibility()
        assertEquals(DONE, flow.step)
        assertFalse(flow.bubble)
        assertTrue(flow.back())
        assertEquals(INPUT, flow.step)
    }

    @Test fun notNowOnlyAppliesToTheAccessibilityStep() {
        val flow = OnboardingFlow(true, true, listOf(MICROPHONE, DIRECT, INPUT), bubble = true)
        flow.declineAccessibility()
        assertEquals(INPUT, flow.step)
        assertTrue(flow.bubble)
    }
}
