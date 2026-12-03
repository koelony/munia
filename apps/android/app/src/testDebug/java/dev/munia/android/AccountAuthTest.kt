package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AccountAuthTest {
    @Test fun validatesInviteRegistrationFields() {
        val validPassword = "a".repeat(12)
        listOf("", "Demo", "with space", "a".repeat(65)).forEach { username ->
            assertEquals(
                "Use 1–64 lowercase letters, digits, _ or -.",
                validateAccountRegistration(username, validPassword, "fixture"),
            )
        }
        listOf("a".repeat(11), "a".repeat(257)).forEach { password ->
            assertEquals(
                "Use a password of 12–256 characters.",
                validateAccountRegistration("demo", password, "fixture"),
            )
        }
        assertNotNull(validateAccountRegistration("demo", validPassword, ""))
        assertNull(validateAccountRegistration("a", validPassword, "fixture"))
        assertNull(validateAccountRegistration("a-0_" + "a".repeat(60), "a".repeat(256), "fixture"))
    }

    @Test fun mapsPublicAccountResponseStatuses() {
        assertEquals("Invalid username or password.", accountAuthError(400))
        assertEquals("Invalid credentials", accountAuthError(401))
        assertEquals("Invite unavailable for this username", accountAuthError(403))
        assertEquals("Too many attempts. Try again in five minutes.", accountAuthError(429))
        assertNull(accountAuthError(200))
    }

    @Test fun usesRemoteDefaultAndPreservesLocalWorkerOverride() {
        assertEquals("https://relay-dev.koelony.com", accountRelayUrl(null))
        assertEquals("https://10.0.2.2:8443", accountRelayUrl("https://10.0.2.2:8443"))
        assertEquals("https://api-dev.koelony.com", accountApi(null))
        assertEquals("http://localhost:8787", accountApi("http://localhost:8787"))
    }
}
