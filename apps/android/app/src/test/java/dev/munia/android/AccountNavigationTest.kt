package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountNavigationTest {
    @Test fun accountRemembersItsOriginAndPairingMode() {
        assertEquals(AccountEntry.SETTINGS, AccountEntry.fromExtra(null))
        assertEquals(AccountEntry.SETTINGS, AccountEntry.fromExtra("unknown"))
        assertEquals("Settings", AccountEntry.fromExtra(AccountEntry.SETTINGS.name).backLabel)
        assertEquals("Relay devices", AccountEntry.fromExtra(AccountEntry.RELAY.name).backLabel)
        assertFalse(AccountEntry.fromExtra(AccountEntry.RELAY.name).requestsPairing)
        assertEquals("Relay devices", AccountEntry.fromExtra(AccountEntry.PAIRING.name).backLabel)
        assertTrue(AccountEntry.fromExtra(AccountEntry.PAIRING.name).requestsPairing)
    }

    @Test fun relayOffersSignInOrManagementAccordingToSession() {
        assertEquals("Open Account", AccountRelayCopy.forSession(false).action)
        assertEquals("Manage account", AccountRelayCopy.forSession(true).action)
    }
}
