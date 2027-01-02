package dev.munia.android

import dev.munia.android.OnboardingStep.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingFlowTest {
    @Test fun cloudHostSelectionAndBackUseTheVisitedPath() {
        val flow = OnboardingFlow(cloudAvailable = true)
        assertEquals(MICROPHONE, flow.step)
        assertFalse(flow.back())
        flow.microphoneGranted()
        flow.signedIn()
        assertEquals(HOST, flow.step)
        flow.connectedOrSkipped(hasAccess = false)
        assertEquals(ACCESS, flow.step)
        assertTrue(flow.back())
        assertEquals(HOST, flow.step)
        flow.advance()
        assertEquals(DIRECT, flow.step)
        flow.connectedOrSkipped(hasAccess = false)
        assertEquals(ACCESS, flow.step)
        flow.back()
        assertEquals(DIRECT, flow.step)
    }

    @Test fun existingConnectionCanContinueFromCloud() {
        val flow = OnboardingFlow(true)
        flow.microphoneGranted()
        flow.connectedOrSkipped(hasAccess = false)
        assertEquals(ACCESS, flow.step)
        flow.back()
        assertEquals(CLOUD, flow.step)
        flow.back()
        assertEquals(MICROPHONE, flow.step)
    }

    @Test fun setupResumesAtThePermissionThenVisitsTheBubbleGuideInOrder() {
        val flow = OnboardingFlow(true, listOf(MICROPHONE, CLOUD, DIRECT))
        flow.connectedOrSkipped(hasAccess = false)
        assertEquals(ACCESS, flow.step)
        val resumed = OnboardingFlow(true, flow.path)
        assertEquals(ACCESS, resumed.step)
        resumed.accessibilityGranted()
        for (step in listOf(TALK, HOLD, GESTURES, MOVE, TROUBLE, BUBBLE_SETTINGS, DONE)) {
            assertEquals(step, resumed.step)
            resumed.advance()
        }
        assertTrue(resumed.back())
        assertEquals(BUBBLE_SETTINGS, resumed.step)
    }

    @Test fun backAndSkipFromHoldReturnToTheVisitedPage() {
        val flow = OnboardingFlow(true, listOf(DIRECT, TALK))
        flow.advance()
        assertEquals(HOLD, flow.step)
        flow.advance()
        assertEquals(GESTURES, flow.step)
        assertTrue(flow.back())
        assertEquals(HOLD, flow.step)
        flow.skipGuide()
        assertEquals(BUBBLE_SETTINGS, flow.step)
        assertTrue(flow.back())
        assertEquals(HOLD, flow.step)
        assertTrue(flow.back())
        assertEquals(TALK, flow.step)
    }

    @Test fun grantedAccessGoesStraightToTheGuideWhichCanBeSkipped() {
        val flow = OnboardingFlow(true, listOf(DIRECT))
        flow.connectedOrSkipped(hasAccess = true)
        assertEquals(TALK, flow.step)
        flow.skipGuide()
        assertEquals(BUBBLE_SETTINGS, flow.step)
        flow.advance()
        assertEquals(DONE, flow.step)
    }

    @Test fun cloudOffSkipsCloudAndBubbleStepsEvenOnRestore() {
        val flow = OnboardingFlow(false, listOf(MICROPHONE, CLOUD, HOST, DIRECT, ACCESS, TALK, HOLD))
        assertEquals(DIRECT, flow.step)
        flow.connectedOrSkipped(hasAccess = true)
        assertEquals(DONE, flow.step)
        val firstRun = OnboardingFlow(false)
        firstRun.microphoneGranted()
        assertEquals(DIRECT, firstRun.step)
    }

    @Test fun unconnectedUsersCanConnectFromTheSummary() {
        val flow = OnboardingFlow(true, listOf(MICROPHONE, DIRECT))
        flow.connectedOrSkipped(hasAccess = false)
        flow.declineAccessibility()
        assertEquals(DONE, flow.step)
        flow.openConnection()
        flow.signedIn()
        flow.connectedOrSkipped(hasAccess = false)
        assertEquals(DONE, flow.step)
        assertTrue(flow.back())
        assertEquals(ACCESS, flow.step)
    }

    @Test fun notNowOnAccessibilityFinishesAndBackAsksAgain() {
        val flow = OnboardingFlow(true, listOf(MICROPHONE, DIRECT))
        flow.connectedOrSkipped(hasAccess = false)
        flow.declineAccessibility()
        assertEquals(DONE, flow.step)
        // A restart from saved progress stays past the disclosure.
        val resumed = OnboardingFlow(true, flow.path)
        assertEquals(DONE, resumed.step)
        assertTrue(resumed.back())
        assertEquals(ACCESS, resumed.step)
    }

    @Test fun notNowOnlyAppliesToTheAccessibilityStep() {
        val flow = OnboardingFlow(true, listOf(MICROPHONE, DIRECT))
        flow.declineAccessibility()
        assertEquals(DIRECT, flow.step)
    }

    @Test fun completeGuideFromHomeVisitsEveryPageBothWays() {
        var guide = HomeGuide(complete = true)
        assertNull(guide.previous())
        for (step in listOf(TALK, HOLD, GESTURES, MOVE)) {
            assertEquals(step, guide.step)
            assertFalse(guide.isLast)
            guide = checkNotNull(guide.next())
        }
        assertEquals(TROUBLE, guide.step)
        assertTrue(guide.isLast)
        assertNull(guide.next())
        assertEquals(MOVE, guide.previous()?.step)
    }

    @Test fun holdToTalkGuideFromHomeIsOnePage() {
        val guide = HomeGuide(complete = false)
        assertEquals(HOLD, guide.step)
        assertTrue(guide.isLast)
        assertNull(guide.next())
        assertNull(guide.previous())
    }
}
