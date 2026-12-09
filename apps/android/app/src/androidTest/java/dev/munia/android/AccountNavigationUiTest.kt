package dev.munia.android

import android.Manifest
import android.animation.ValueAnimator
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.ImageButton
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

class AccountNavigationUiTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val arguments = InstrumentationRegistry.getArguments()
    private val context get() = runner.targetContext
    private val account get() = prefs("account-dev")
    private val navigation get() = prefs("main-navigation")
    private val component get() = ComponentName(context, MuniaKeyboard::class.java).flattenToShortString()
    private var activity: MainActivity? = null
    private val originalPreferences = mutableMapOf<SharedPreferences, Map<String, *>>()

    @Before fun resetFixtures() {
        for (store in listOf(account, navigation, prefs("speech_setup"), prefs("voice_preferences"))) {
            originalPreferences[store] = store.all
            store.edit().clear().commit()
        }
    }

    @After fun restoreFixtures() {
        finishActivity()
        for ((store, original) in originalPreferences) {
            val edits = store.edit().clear()
            for ((key, value) in original) {
                when (value) {
                    is Boolean -> edits.putBoolean(key, value)
                    is Float -> edits.putFloat(key, value)
                    is Int -> edits.putInt(key, value)
                    is Long -> edits.putLong(key, value)
                    is String -> edits.putString(key, value)
                    is Set<*> -> edits.putStringSet(key, value.filterIsInstance<String>().toSet())
                }
            }
            edits.commit()
        }
    }

    @Test fun bottomTabsKeepOrderAccessibilityAndSelectionAcrossRelaunch() {
        val first = launch()
        onMain {
            val nav = views(first).filterIsInstance<BottomNavigation>().single()
            val tabs = descendants(nav).filter { it.isClickable && it.contentDescription != null }
            assertEquals(listOf("Home", "Account", "Settings", "About"), tabs.map { it.contentDescription.toString() }.toList())
            for (tab in tabs) {
                assertEquals(tab.contentDescription, tab.tooltipText)
                assertTrue(tab.isFocusable)
                assertTrue(tab.minimumHeight >= first.dp(MIN_TOUCH_DP))
            }
            assertTrue(tabs.first().isSelected)
        }
        click(first, "About")
        assertText(first, "About Munia")
        val reopened = launch()
        assertText(reopened, "About Munia")
        onMain { assertTrue(requireNotNull(find(reopened, "About")).isSelected) }
        click(reopened, "Account")
        assertText(reopened, "Account · Koel Cloud")
        onMain { assertTrue(requireNotNull(find(reopened, "Account")).isSelected) }
    }

    @Test fun googleIsAlwaysOfferedAndPasswordsRequireTheAgentFlag() {
        val expectedAgentLogin = arguments.getString("expectedAgentLogin")?.toBooleanStrict() ?: false
        assertEquals(expectedAgentLogin, BuildConfig.AGENT_TEST_LOGIN)
        val current = launch("ACCOUNT")
        assertText(current, "Account · Koel Cloud")
        assertText(current, "Connect your devices from anywhere")
        onMain {
            assertTrue(find(current, "Sign in with Google") is ImageButton)
            for (copy in listOf("Username", "Password", "Test login (agents)", "Sign in with password", "Create a test account")) {
                assertEquals(copy, expectedAgentLogin, find(current, copy) != null)
            }
            for (old in listOf("Advanced", "API URL", "Relay URL", "Save URLs", "Import relay CA certificate")) {
                assertNull(old, find(current, old))
            }
        }
        if (expectedAgentLogin) {
            click(current, "Create a test account")
            click(current, "Create test account")
            assertText(current, "Use 1–64 lowercase letters, digits, _ or -.")
            click(current, "Back to test sign-in")
            assertText(current, "Sign in with password")
        }
    }

    @Test fun devicesRoutesSignedOutAndConnectedCloudActionsToTheAccountTab() {
        var current = launch("SETTINGS")
        assertText(current, "Koel Cloud")
        click(current, "Sign in")
        assertText(current, "Account · Koel Cloud")
        onMain { assertTrue(requireNotNull(find(current, "Account")).isSelected) }
        account.edit().putBoolean("expired", true).commit()
        await("Account attention state") {
            find(current, "Account")?.stateDescription == "Sign in again"
        }
        click(current, "Settings")
        assertText(current, "Sign in again")

        account.edit().clear().putString("session-origin", BuildConfig.KOEL_API_URL)
            .putString("token", "offline-fixture").putString("username", "fixture-user").commit()
        current = launch("SETTINGS")
        assertText(current, "Connected · fixture-user")
        assertText(current, "Register this device")
        onMain { assertNull(find(current, "No host available")) }
        onMain {
            val connected = requireNotNull(find(current, "Koel Cloud, Connected · fixture-user"))
            // Exercise the stored callback with a signed-out fixture so opening Account makes no RPC.
            account.edit().clear().commit()
            assertTrue(connected.performClick())
        }
        assertText(current, "Account · Koel Cloud")
        assertText(current, "Sign in with Google")
    }

    @Test fun settingsSectionsKeepPairingCollapsedAndAppearanceOnOneRow() {
        val settings = launch("SETTINGS")
        for (title in listOf("Devices", "Keyboard", "Appearance", "Scan QR code", "Pair a device")) {
            assertText(settings, title)
        }
        onMain {
            for (removed in listOf("Open speech setup", "Model download", "Download model", "Open Account", "Get Tailscale")) {
                assertNull(removed, find(settings, removed))
            }
            val options = listOf("System", "Light", "Dark").map { requireNotNull(find(settings, it)) }
            assertTrue(options.all { it is ImageButton && it.parent === options.first().parent })
            assertEquals(listOf(true, false, false), options.map { it.isSelected })
        }
        val current = click(settings, "Pair manually  ▾")
        assertText(current, "IP address")
        assertText(current, "Port")
        assertText(current, "Pairing code")
        onMain { assertNull(find(current, "Copy this device’s Endpoint ID")) }
        click(current, "Pair manually  ▴")
        onMain {
            assertNull(find(current, "Pairing code"))
            assertEquals("Collapsed", find(current, "Pair manually  ▾")?.stateDescription)
        }
    }

    @Test fun checklistRequiresMicrophoneConnectionAndKeyboardBeforeShowingTry() {
        val inputMethod = context.getSystemService(InputMethodManager::class.java)
        val wasEnabled = inputMethod.enabledInputMethodList.any { it.id == component }
        val previousIme = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        try {
            shell("ime disable $component")
            var home = launch("HOME")
            assertGate(home)
            await("checklist layout") { (find(home, "Connect")?.width ?: 0) > 0 }
            onMain {
                val connect = requireNotNull(find(home, "Connect"))
                val keyboard = requireNotNull(find(home, "Set up"))
                assertEquals(connect.width, keyboard.width)
                assertEquals(boundsX(connect), boundsX(keyboard))
                assertTrue((keyboard.parent as View).top < (connect.parent as View).top)
            }

            val config = SpeechSetup(context)
            val pairing = RelayDevice("10.254.254.254:48123", "ab".repeat(32), "Fixture device")
            config.relay = pairing
            assertEquals(pairing, config.relay)
            home = launch("HOME")
            assertGate(home)
            onMain { assertEquals("Connect a device, complete", find(home, "Connect a device")?.contentDescription) }

            shell("ime enable $component")
            if (arguments.getString("expectMicrophonePrompt") == "true") {
                assertFalse("Reset the test app's microphone grant before this run", context.canRecord())
            }
            if (!context.canRecord()) {
                await("only microphone remains") { find(home, "Enable Munia Keyboard, complete") != null }
                assertGate(home)
                runner.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
            }
            home = launch("HOME")
            assertText(home, "Try voice input")
            assertText(home, "Translate")
            onMain {
                assertNull(find(home, "Set up first"))
                val link = requireNotNull(find(home, "Language settings")) as TextView
                assertTrue(link.paintFlags and Paint.UNDERLINE_TEXT_FLAG != 0)
            }
            click(home, "Language settings")
            assertText(home, "Translation languages")

            shell("ime disable $component")
            home = launch("HOME")
            assertGate(home)
            assertText(home, "Enable Munia Keyboard")
        } finally {
            if (wasEnabled) shell("ime enable $component")
            previousIme?.takeIf { it.matches(Regex("[a-zA-Z0-9_./]+")) }?.let { shell("ime set $it") }
            if (!wasEnabled) shell("ime disable $component")
        }
    }

    @Test fun buildConfigSuppliesOriginsAndTheOptionalRelayCa() {
        val expectedApi = arguments.getString("expectedApi") ?: "https://api-dev.koelony.com"
        val expectedRelay = arguments.getString("expectedRelay") ?: "https://relay-dev.koelony.com"
        val expectsCa = arguments.getString("expectedRelayCa") == "true"
        assertEquals(expectedApi, AccountService(context).api)
        assertEquals(expectedRelay, BuildConfig.KOEL_RELAY_URL)
        assertEquals(expectsCa, BuildConfig.KOEL_RELAY_CA)
        account.edit().putString("session-origin", expectedApi).putString("token", "offline-fixture")
            .putString("approved-host", "ab".repeat(32)).putBoolean("force", true).commit()
        assertEquals(expectedRelay, SpeechSetup(context).relay?.locator)
        assertEquals("ab".repeat(32), account.getString("selected-host", null))
        assertFalse(account.contains("force"))
        val bundled = bundledRelayCa(context)
        if (expectsCa) {
            val certificate = CertificateFactory.getInstance("X.509")
                .generateCertificate(requireNotNull(bundled).inputStream()) as X509Certificate
            assertTrue(certificate.basicConstraints >= 0)
        } else {
            assertNull(bundled)
        }
    }

    @Test fun migrationKeepsSameOriginSessionsAndClearsDifferentOriginSessions() {
        val speech = prefs("speech_setup")
        account.edit().putString("api", BuildConfig.KOEL_API_URL + "/")
            .putString("relay", "https://old-relay.example.invalid")
            .putString("token", "offline-fixture").commit()
        speech.edit().putString("relay_check", "ok:relay").commit()
        val migrated = accountPreferences(context)
        assertEquals("offline-fixture", migrated.getString("token", null))
        assertEquals(BuildConfig.KOEL_API_URL, migrated.getString("session-origin", null))
        assertFalse(migrated.contains("api"))
        assertFalse(migrated.contains("relay"))
        assertFalse(speech.contains("relay_check"))

        account.edit().clear().putString("api", "https://old-api.example.invalid")
            .putString("token", "offline-fixture").putString("iv", "fixture-iv").commit()
        speech.edit().putString("relay_check", "ok:relay").commit()
        val expired = accountPreferences(context)
        assertTrue(expired.getBoolean("expired", false))
        for (obsolete in listOf("api", "token", "iv", "session-origin")) assertFalse(expired.contains(obsolete))
        assertFalse(speech.contains("relay_check"))
    }

    @Test fun reducedMotionStopsTheFlockAndKeepsTheHeaderArt() {
        val previousScale = shell("settings get global animator_duration_scale").trim()
        try {
            shell("settings put global animator_duration_scale 1")
            val home = launch("HOME")
            val flock = onMain { views(home).filterIsInstance<BackgroundFlock>().single() }
            val header = onMain { views(home).filterIsInstance<MuniaScene>().single() }
            await("visible flock with animations on") { paints(flock) }
            shell("settings put global animator_duration_scale 0")
            await("flock fully disappears at animator scale zero") {
                ValueAnimator.getDurationScale() == 0f && !paints(flock)
            }
            onMain { assertTrue(paints(header)) }
        } finally {
            if (previousScale.toFloatOrNull() == null) shell("settings delete global animator_duration_scale")
            else shell("settings put global animator_duration_scale $previousScale")
        }
    }

    private fun assertGate(home: MainActivity) {
        assertText(home, "Set up first")
        onMain {
            for (copy in listOf("Try voice input", "Dictate", "Translate", "Language settings")) {
                assertNull(copy, find(home, copy))
            }
        }
    }

    private fun launch(tab: String? = null): MainActivity {
        finishActivity()
        if (tab != null) navigation.edit().putString("tab", tab).commit()
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        return (runner.startActivitySync(intent) as MainActivity).also { activity = it }
    }

    private fun finishActivity() {
        activity?.let { current -> onMain { current.finish() } }
        runner.waitForIdleSync()
        activity = null
    }

    private fun click(current: MainActivity, copy: String): MainActivity {
        onMain { assertTrue("Tap $copy", requireNotNull(find(current, copy, clickable = true)).performClick()) }
        runner.waitForIdleSync()
        return current
    }

    private fun assertText(current: MainActivity, copy: String) {
        onMain { assertNotNull(copy, find(current, copy)) }
    }

    private fun find(current: MainActivity, copy: String, clickable: Boolean = false) =
        views(current).firstOrNull {
            it.isShown && (!clickable || it.isClickable) &&
                (it.contentDescription?.toString() == copy || (it as? TextView)?.text?.toString() == copy)
        }

    private fun views(current: MainActivity) = descendants(current.window.decorView)

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) {
            repeat(view.childCount) { yieldAll(descendants(view.getChildAt(it))) }
        }
    }

    private fun boundsX(view: View): Int {
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return location[0]
    }

    private fun paints(view: View): Boolean {
        if (view.width == 0 || view.height == 0) return false
        val w = maxOf(1, view.width / 4)
        val h = maxOf(1, view.height / 4)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(bitmap)
            canvas.scale(.25f, .25f)
            view.draw(canvas)
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            pixels.any { it != 0 }
        } finally {
            bitmap.recycle()
        }
    }

    private fun await(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 6_000
        do {
            if (onMain(condition)) return
            SystemClock.sleep(40)
        } while (SystemClock.uptimeMillis() < deadline)
        error("Timed out waiting for $description")
    }

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        runner.runOnMainSync { result = runCatching(block) }
        return checkNotNull(result).getOrThrow()
    }

    private fun prefs(name: String) = context.getSharedPreferences(name, 0)

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(runner.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }
}
