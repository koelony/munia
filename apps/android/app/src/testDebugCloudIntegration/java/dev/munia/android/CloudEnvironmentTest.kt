package dev.munia.android

import android.content.Context
import java.io.File
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** An update that moves the same app from one Koel Cloud service to another, such as staging to production. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CloudEnvironmentTest {
    private val context = RuntimeEnvironment.getApplication()
    private val account = context.getSharedPreferences("account-dev", Context.MODE_PRIVATE)
    private val setup = context.getSharedPreferences("speech_setup", Context.MODE_PRIVATE)
    private val dictionary = DictionaryFile(context.noBackupFilesDir)
    private val localPairing = RelayDevice("192.168.1.20:42179", "a".repeat(64), "Desk").toJson()
    private val localWord = DictionaryEntry(EntryType.WORD, "Mong Kok")
    private val cloudWord = DictionaryEntry(EntryType.WORD, "Staging only")
    private val unsentWord = DictionaryEntry(EntryType.WORD, "Not yet uploaded")

    // The test app has already started once on this build's own service.
    @Before fun freshInstall() {
        context.getSharedPreferences("cloud-environment", Context.MODE_PRIVATE).edit().clear().commit()
        account.edit().clear().commit()
        setup.edit().clear().commit()
        File(context.noBackupFilesDir, "account-ed25519").delete()
        File(context.noBackupFilesDir, "dictionary.json").delete()
    }

    /** Keys left after the reset. The running app's dictionary sync also records that it stopped. */
    private fun remainingAccountKeys() = account.all.keys - "dictionary-account-reset"

    private fun signedInOn(service: String) {
        account.edit()
            .putString("token", "sealed-session").putString("iv", "iv").putString("session-origin", service)
            .putString("username", "google-1").putString("display-name", "Tester").putString("email", "tester@example.invalid")
            .putString("plan", "lite").putString("devices", "[]").putBoolean("registered", true)
            .putString("selected-host", "b".repeat(64)).putString("admitted-host", "b".repeat(64))
            .putString("account-locator-host", "b".repeat(64)).putString("account-direct-locators", "192.168.1.30:1")
            .putBoolean(CloudStayConnectedService.KEY, true).putString(DICTIONARY_OWNER, "staging-owner")
            .commit()
        setup.edit().putString("relay", localPairing).putString("relay_check", "ok:lan")
            .putString("account_check_host", "b".repeat(64)).putString("account_check", "ok:relay").commit()
        dictionary.write(DictionaryState(
            DictionaryBook().put(localWord),
            mapOf("staging-owner" to CloudDictionary(DictionaryBook().put(cloudWord), recovery = DictionaryBook().put(unsentWord))),
        ))
    }

    @Test fun productionUpdateOverStagingBuildAsksForSignInAndKeepsNothingFromStaging() {
        CloudEnvironment.bind(context, STAGING)
        signedInOn(STAGING)
        val lanSeed = PhoneIdentity.seed(context).copyOf()
        val stagingAccountKey = PhoneIdentity.accountId(context)

        CloudEnvironment.bind(context, PRODUCTION)

        // Sign-in is asked, and no session, profile, plan, device list or host choice is left.
        assertTrue(account.getBoolean("expired", false))
        assertEquals(setOf("expired"), remainingAccountKeys())
        assertFalse(account.getBoolean("dictionary-account-reset", false))
        assertNull(selectedAccountHost(context))
        assertFalse(CloudStayConnectedService.enabled(context))
        // Account pairing gets a new device key. The production service never sees the staging one.
        assertNotEquals(stagingAccountKey, PhoneIdentity.accountId(context))
        // Direct pairings and the device's own identity for them stay. They never use a hosted service.
        assertArrayEquals(lanSeed, PhoneIdentity.seed(context))
        assertEquals(localPairing, setup.getString("relay", null))
        assertFalse(setup.contains("relay_check") || setup.contains("account_check") || setup.contains("account_check_host"))
        // Cloud dictionary copies and unsent cloud edits are gone. The local dictionary stays.
        val words = dictionary.read()
        assertEquals(listOf(localWord.text), words.book.items.map { it.text })
        assertTrue(words.clouds.isEmpty())
    }

    @Test fun staysSignedInWhenAnUpdateKeepsTheSameService() {
        CloudEnvironment.bind(context, STAGING)
        signedInOn(STAGING)
        val key = PhoneIdentity.accountId(context)

        CloudEnvironment.bind(context, STAGING)

        assertEquals("sealed-session", account.getString("token", null))
        assertEquals(key, PhoneIdentity.accountId(context))
        assertEquals(1, dictionary.read().clouds.size)
    }

    @Test fun aChangeIsAppliedOnce() {
        CloudEnvironment.bind(context, STAGING)
        signedInOn(STAGING)
        CloudEnvironment.bind(context, PRODUCTION)
        val productionKey = PhoneIdentity.accountId(context)
        account.edit().putString("token", "production-session").putString("session-origin", PRODUCTION).commit()

        CloudEnvironment.bind(context, PRODUCTION)

        assertEquals("production-session", account.getString("token", null))
        assertEquals(productionKey, PhoneIdentity.accountId(context))
    }

    @Test fun anOlderBuildsSessionOnAnotherServiceIsDropped() {
        // Builds before the marker recorded the service only with the session.
        signedInOn(STAGING)
        val key = PhoneIdentity.accountId(context)

        CloudEnvironment.bind(context, PRODUCTION)

        assertFalse(account.contains("token"))
        assertNotEquals(key, PhoneIdentity.accountId(context))
        assertTrue(dictionary.read().clouds.isEmpty())
    }

    @Test fun aSignedOutTesterStillLosesStagingDataOnTheWayToProduction() {
        CloudEnvironment.bind(context, STAGING)
        signedInOn(STAGING)
        account.edit().clear().putBoolean("expired", false).commit()
        val key = PhoneIdentity.accountId(context)

        CloudEnvironment.bind(context, PRODUCTION)

        // Nobody was signed in, so there's no expired session to report.
        assertEquals(emptySet<String>(), remainingAccountKeys())
        assertNotEquals(key, PhoneIdentity.accountId(context))
        assertTrue(dictionary.read().clouds.isEmpty())
        assertEquals(listOf(localWord.text), dictionary.read().book.items.map { it.text })
    }

    @Test fun aFreshInstallRecordsItsServiceWithoutResettingAnything() {
        val lanSeed = PhoneIdentity.seed(context).copyOf()

        CloudEnvironment.bind(context, PRODUCTION)

        assertFalse(File(context.noBackupFilesDir, "account-ed25519").exists())
        assertArrayEquals(lanSeed, PhoneIdentity.accountSeed(context))
        assertEquals(PRODUCTION, context.getSharedPreferences("cloud-environment", Context.MODE_PRIVATE).getString("api", null))
    }

    @Test fun aDamagedDictionaryIsLeftForTheStoreToReport() {
        CloudEnvironment.bind(context, STAGING)
        val damaged = File(context.noBackupFilesDir, "dictionary.json").apply { writeText("{\"version\":99}") }

        CloudEnvironment.bind(context, PRODUCTION)

        assertEquals("{\"version\":99}", damaged.readText())
    }

    private companion object {
        const val STAGING = "https://api-staging.koelony.com"
        const val PRODUCTION = "https://api.koelony.com"
    }
}
