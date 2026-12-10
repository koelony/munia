package dev.munia.android

import org.junit.Assert.*
import org.junit.Test

class KeyboardGuideFlowTest {
    @Test fun enablingRenumbersAndBackWaitsForANewSignal() {
        val flow = KeyboardGuideFlow(false)
        assertEquals(4, flow.total)
        assertTrue(flow.detected(true, false, false, false))
        flow.next(true)
        assertEquals(3, flow.total)
        assertEquals(1, flow.number)
        assertFalse(flow.canGoBack)
        flow.next(true)
        flow.back()
        assertFalse(flow.detected(true, true, false, false))
        assertFalse(flow.detected(true, false, false, false))
        assertTrue(flow.detected(true, true, false, false))
    }

    @Test fun skipWorksWithoutKeyboardSignals() {
        val flow = KeyboardGuideFlow(false)
        repeat(4) { flow.next(false) }
        assertEquals(KeyboardGuideStep.FINISHED, flow.step)
        flow.next(false)
        assertEquals(KeyboardGuideStep.FINISHED, flow.step)
    }
}
