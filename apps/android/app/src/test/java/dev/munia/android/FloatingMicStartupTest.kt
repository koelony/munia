package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingMicStartupTest {
    private class FakeService {
        val startup = FloatingMicStartup()
        val events = mutableListOf<String>()

        fun tap(): Int = checkNotNull(startup.begin(
            onStopped = { events += "interrupted" },
            onReady = { events += if (it) "open mic" else "no mic" },
        ))

        fun command(id: Int, granted: Boolean = true) {
            var attempted = false
            startup.onStartCommand(id, promote = {
                attempted = true
                events += "foreground"
                granted
            }, stop = {
                check(attempted)
                events += "stop"
            }, onActive = { events += "active" })
        }
    }

    @Test fun cancelsAnOpeningTakeWithoutStoppingThePendingAndroidStart() {
        val service = FakeService()
        val id = service.tap()
        service.startup.cancel()
        service.startup.cancel()
        assertEquals(listOf("no mic"), service.events)
        assertNull(service.startup.begin({}, {}))

        service.command(id)
        service.startup.destroyed(id)
        assertEquals(listOf("no mic", "foreground", "stop"), service.events)
        assertFalse(service.startup.running)
        assertNotNull(service.startup.begin({}, {}))
    }

    @Test fun acceptsThenStopsAndIgnoresDestructionFromAnEarlierTake() {
        val service = FakeService()
        val first = service.tap()
        service.command(first)
        assertTrue(service.startup.running)
        service.startup.cancel()
        assertFalse(service.startup.running)

        val second = service.tap()
        service.startup.destroyed(first)
        service.command(second)
        service.startup.destroyed(second)
        assertEquals(listOf("foreground", "active", "open mic", "stop",
            "foreground", "active", "open mic", "interrupted"), service.events)
        assertFalse(service.startup.running)
    }

    @Test fun attemptsForegroundBeforeStoppingWhenPermissionWasRevoked() {
        val service = FakeService()
        service.command(service.tap(), granted = false)
        assertEquals(listOf("foreground", "stop", "no mic"), service.events)
        assertFalse(service.startup.running)
    }

    @Test fun acknowledgesATimedOutOrUnownedStartWithoutOpeningTheMic() {
        val service = FakeService()
        val id = service.tap()
        service.startup.timeout(id)
        service.command(id)
        service.command(0)
        assertEquals(listOf("no mic", "foreground", "stop", "foreground", "stop"), service.events)
        assertFalse(service.startup.running)
    }

    @Test fun anAndroidLaunchRejectionHasNoServiceToStop() {
        val service = FakeService()
        service.startup.launchFailed(service.tap())
        assertEquals(listOf("no mic"), service.events)
        assertNotNull(service.startup.begin({}, {}))
    }
}
