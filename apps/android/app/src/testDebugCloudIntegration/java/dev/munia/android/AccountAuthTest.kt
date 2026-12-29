package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class AccountAuthTest {
    @Test fun validatesRegistrationFields() {
        val validPassword = "a".repeat(12)
        listOf("", "Demo", "with space", "a".repeat(65)).forEach { username ->
            assertEquals(
                R.string.account_user_help,
                validateAccountRegistration(username, validPassword),
            )
        }
        listOf("a".repeat(11), "a".repeat(257)).forEach { password ->
            assertEquals(
                R.string.account_password_help,
                validateAccountRegistration("demo", password),
            )
        }
        assertNull(validateAccountRegistration("a", validPassword))
        assertNull(validateAccountRegistration("a-0_" + "a".repeat(60), "a".repeat(256)))
    }

    @Test fun mapsPublicAccountResponseStatuses() {
        assertEquals(R.string.account_invalid_login, accountAuthError(400))
        assertEquals(R.string.account_invalid_credentials, accountAuthError(401))
        assertEquals(R.string.account_unavailable_name, accountAuthError(409))
        assertEquals(R.string.account_rate, accountAuthError(429))
        assertNull(accountAuthError(200))
    }

    @Test fun cloudBuildSettingsAreOriginsWithoutPathsOrCredentials() {
        val api = URI(BuildConfig.KOEL_API_URL)
        val relay = URI(BuildConfig.KOEL_RELAY_URL)
        assertTrue(api.scheme == "https" || (api.scheme == "http" && api.host in listOf("127.0.0.1", "10.0.2.2")))
        assertEquals("https", relay.scheme)
        for (origin in listOf(api, relay)) {
            assertFalse(origin.host.isNullOrEmpty())
            assertTrue(origin.rawPath.isNullOrEmpty())
            assertNull(origin.rawUserInfo)
            assertNull(origin.rawQuery)
            assertNull(origin.rawFragment)
        }
    }
}
