package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudConnectionLifetimeTest {
    @Test fun screenOnKeepsActiveAndRecentlyUsedInputWarm() {
        val lifetime = CloudConnectionLifetime()
        assertNull(lifetime.deadline(0, inputActive = false, persistent = false))
        lifetime.used(0)
        assertEquals(Long.MAX_VALUE, lifetime.deadline(20, inputActive = true, persistent = false))
        lifetime.used(20)
        val deadline = 20 + CLOUD_RECENT_USE_MS
        assertEquals(deadline, lifetime.deadline(deadline - 1, inputActive = false, persistent = false))
        assertNull(lifetime.deadline(deadline, inputActive = false, persistent = false))
    }

    @Test fun screenOffUsesElapsedTimeAndPrewarmsOnWake() {
        val lifetime = CloudConnectionLifetime()
        lifetime.used(0)
        lifetime.screenChanged(interactive = false, now = 50, inputActive = true)
        val deadline = 50 + CLOUD_RECENT_USE_MS
        assertEquals(deadline, lifetime.deadline(deadline - 1, inputActive = true, persistent = false))
        assertFalse(lifetime.screenGraceExpired(deadline - 1))
        assertTrue(lifetime.screenGraceExpired(deadline))
        assertNull(lifetime.deadline(deadline, inputActive = true, persistent = false))
        val wake = deadline + 2 * CLOUD_RECENT_USE_MS
        lifetime.screenChanged(interactive = true, now = wake, inputActive = false)
        assertEquals(wake + CLOUD_RECENT_USE_MS, lifetime.deadline(wake, inputActive = false, persistent = false))
    }

    @Test fun persistentModeSurvivesScreenOffAndExplicitDisconnectClearsRecentUse() {
        val lifetime = CloudConnectionLifetime()
        lifetime.used(0)
        lifetime.screenChanged(interactive = false, now = 0, inputActive = false)
        assertEquals(Long.MAX_VALUE,
            lifetime.deadline(2 * CLOUD_RECENT_USE_MS, inputActive = false, persistent = true))
        lifetime.forgetInput()
        lifetime.screenChanged(interactive = true, now = 2 * CLOUD_RECENT_USE_MS, inputActive = false)
        assertNull(lifetime.deadline(2 * CLOUD_RECENT_USE_MS, inputActive = false, persistent = false))
    }
}
