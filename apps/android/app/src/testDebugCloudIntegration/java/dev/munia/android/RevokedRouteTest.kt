package dev.munia.android

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class RevokedRouteTest {
    private val context = RuntimeEnvironment.getApplication()
    private val service = AccountService(context)
    private val prefs = service.prefs

    private fun select() {
        prefs.edit().putString("token", "session").putString("session-origin", BuildConfig.KOEL_API_URL)
            .putBoolean("registered", true).apply()
        service.selectHost("session", "host", "Desktop")
        prefs.edit().putString("admitted-host", "host").putBoolean(CloudStayConnectedService.KEY, true).apply()
    }

    @Test fun revocationStopsRedialAndForgetsAdmission() {
        select()
        val device = checkNotNull(selectedAccountRelay(context))
        service.clearRevokedRoute("session", "host", false)
        service.rememberAdmission(device)
        assertNull(selectedAccountRelay(context))
        assertFalse(prefs.contains("admitted-host"))
        assertFalse(CloudStayConnectedService.enabled(context))
        assertTrue(prefs.getBoolean("registered", false))
    }

    @Test fun staleHostAndSessionCannotClearAnotherRoute() {
        select()
        service.clearRevokedRoute("old-session", "host", true)
        service.clearRevokedRoute("session", "old-host", false)
        assertEquals("host", selectedAccountRelay(context)?.hostEndpointId)
    }

    @Test fun revokedPhoneLosesRegistrationAndHost() {
        select()
        service.clearRevokedRoute("session", null, true)
        assertNull(selectedAccountRelay(context))
        assertFalse(prefs.getBoolean("registered", false))
    }
}
