package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImeCloudActivityTest {
    private val queued = ArrayDeque<Runnable>()
    private val states = mutableListOf<Boolean>()
    private val activity = ImeCloudActivity(queued::addLast) { states.add(it) }

    @Test fun inputAndVisibleWindowPublishOneActivationAfterCallbacks() {
        activity.onInput(true)
        assertTrue(queued.isEmpty())
        activity.onWindow(true)
        activity.onWindow(true)
        assertTrue(states.isEmpty())
        assertEquals(1, queued.size)
        queued.removeFirst().run()
        assertEquals(listOf(true), states)
    }

    @Test fun losingVisibilityBeforeDispatchSkipsWarmup() {
        activity.onWindow(true)
        activity.onInput(true)
        activity.onInput(false)
        activity.onWindow(false)
        queued.removeFirst().run()
        assertTrue(states.isEmpty())
    }

    @Test fun finishingAndHidingPublishOneDeactivation() {
        activity.onWindow(true)
        activity.onInput(true)
        queued.removeFirst().run()
        activity.onInput(false)
        activity.onWindow(false)
        assertEquals(1, queued.size)
        queued.removeFirst().run()
        assertEquals(listOf(true, false), states)
    }

    @Test fun ineligibleEditorDoesNotWarmEvenWithWindowShown() {
        activity.onWindow(true)
        activity.onInput(false)
        assertTrue(queued.isEmpty())
    }
}
