package dev.munia.android

import android.app.Activity
import android.app.Instrumentation.ActivityMonitor
import android.content.ComponentName
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AccountNavigationUiTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context get() = runner.targetContext
    private val prefs get() = context.getSharedPreferences("account-dev", Activity.MODE_PRIVATE)
    private var originalToken: String? = null
    private var originalExpired: Boolean? = null
    private var main: Activity? = null
    private var account: Activity? = null

    @Before fun signOutFixture() {
        originalToken = prefs.getString("token", null)
        originalExpired = prefs.all["expired"] as? Boolean
        prefs.edit().remove("token").remove("expired").commit()
    }

    @After fun restore() {
        runner.runOnMainSync {
            account?.finish()
            main?.finish()
        }
        prefs.edit().putString("token", originalToken).apply {
            val expired = originalExpired
            if (expired == null) remove("expired") else putBoolean("expired", expired)
        }.commit()
    }

    @Test fun settingsOpensAccountAndReturnsToSettings() {
        val home = launch()
        click(home, "Settings")
        assertText(home, "Open speech setup")
        withAccount(home, "Account (dev)") { page ->
            assertText(page, "Sign in to Koelony")
            click(page, "Settings")
        }
        assertText(home, "Open speech setup")
    }

    @Test fun relayOffersBothAccountActionsAndReturnsToRelay() {
        val relay = launch(MainActivity.OPEN_SPEECH_SETUP)
        assertText(relay, "Use Koel Cloud for seamless relay")
        withAccount(relay, "Open Account") { page ->
            assertText(page, "Account (dev)")
            click(page, "Relay devices")
        }
        assertText(relay, "Open Account")

        // Only the Relay card reads this stand-in token. Intercept the launch before any RPC.
        prefs.edit().putString("token", "fixture").commit()
        runner.runOnMainSync { relay.finish() }
        runner.waitForIdleSync()
        val signedInRelay = launch(MainActivity.OPEN_SPEECH_SETUP)
        assertText(signedInRelay, "Koel Cloud connected")
        assertText(signedInRelay, "Request pairing")
        runner.runOnMainSync { assertNull(text(signedInRelay.window.decorView, "Open Account")) }
        val monitor = ActivityMonitor("dev.munia.android.AccountActivity", null, true)
        runner.addMonitor(monitor)
        try {
            click(signedInRelay, "Manage account")
            assertEquals(1, monitor.hits)
        } finally {
            runner.removeMonitor(monitor)
        }
    }

    @Test fun savingUrlsFromTheKeyboardUpdatesAnExistingPairing() {
        val originalApi = prefs.getString("api", null)
        val originalRelay = prefs.getString("relay", null)
        val originalHost = prefs.getString("approved-host", null)
        val originalForce = prefs.all["force"] as? Boolean
        val setup = SpeechSetup(context)
        val originalCheck = setup.relayCheck
        // Use a visible IME even when the emulator's selected automation IME is headless.
        val component = ComponentName(context, MuniaKeyboard::class.java).flattenToShortString()
        val originalIme = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        val alreadyEnabled = context.getSystemService(InputMethodManager::class.java)
            .enabledInputMethodList.any { it.id == component }
        fun ime(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
            runner.uiAutomation.executeShellCommand("ime $command")
        ).bufferedReader().use { it.readText() }
        try {
            ime("enable $component")
            ime("set $component")
            prefs.edit().remove("api").remove("relay").commit()
            val origin = launch()
            click(origin, "Settings")
            withAccount(origin, "Account (dev)") { page ->
                click(page, "Advanced  ▾")
                fun relayField() = text(page.window.decorView, "Relay URL") as EditText
                val local = "https://10.0.2.2:8443"
                val remote = "https://relay-dev.koelony.com"
                runner.runOnMainSync {
                    assertEquals(remote, relayField().text.toString())
                    relayField().setText(local)
                }
                click(page, "Save URLs")
                assertText(page, "Saved")
                assertEquals(local, prefs.getString("relay", null))

                // Insert an already-approved fixture without starting an account service request.
                val host = "ab".repeat(32)
                prefs.edit().putString("approved-host", host).putBoolean("force", true)
                    .putString("token", "fixture").commit()
                assertEquals(local, setup.relay?.locator)
                setup.relayCheck = RelayCheck(null, "relay")
                runner.runOnMainSync {
                    val field = relayField()
                    field.requestFocus()
                    field.setText(remote)
                    page.window.insetsController!!.show(WindowInsets.Type.ime())
                }
                waitForKeyboard(page, visible = true)
                runner.runOnMainSync {
                    assertEquals(EditorInfo.IME_ACTION_DONE, relayField().imeOptions and EditorInfo.IME_MASK_ACTION)
                    relayField().onEditorAction(EditorInfo.IME_ACTION_DONE)
                }
                waitForKeyboard(page, visible = false)
                assertText(page, "Saved")
                assertEquals(remote, prefs.getString("relay", null))
                assertEquals(RelayDevice(remote, host, "Koelony relay"), setup.relay)
                assertNull(setup.relayCheck)
            }
        } finally {
            if (originalIme != component && ComponentName.unflattenFromString(originalIme) != null)
                ime("set $originalIme")
            if (!alreadyEnabled) ime("disable $component")
            prefs.edit().putString("api", originalApi).putString("relay", originalRelay)
                .putString("approved-host", originalHost).remove("token").apply {
                    if (originalForce == null) remove("force") else putBoolean("force", originalForce)
                }.commit()
            setup.relayCheck = originalCheck
        }
    }

    private fun waitForKeyboard(page: Activity, visible: Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000L
        var showing = !visible
        while (showing != visible && SystemClock.uptimeMillis() < deadline) {
            runner.runOnMainSync {
                showing = page.window.decorView.rootWindowInsets.isVisible(WindowInsets.Type.ime())
            }
            if (showing != visible) SystemClock.sleep(25)
        }
        assertEquals("Keyboard visibility", visible, showing)
    }

    @Test fun createFormValidatesAndShowsAccountResponses() {
        val responseStatus = AtomicInteger(400)
        val paths = LinkedBlockingQueue<String>()
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            val thread = Thread {
                while (!server.isClosed) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    socket.use {
                        it.soTimeout = 5_000
                        val reader = it.getInputStream().bufferedReader()
                        val path = reader.readLine().split(' ')[1]
                        var length = 0
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                length = line.substringAfter(':').trim().toInt()
                            }
                        }
                        repeat(length) { reader.read() }
                        paths.put(path)
                        val response = "HTTP/1.1 ${responseStatus.get()} Fixture\r\n" +
                            "Content-Length: 2\r\nConnection: close\r\n\r\n{}"
                        it.getOutputStream().write(response.toByteArray())
                    }
                }
            }.apply { isDaemon = true; start() }
            val originalApi = prefs.getString("api", null)
            prefs.edit().putString("api", "http://127.0.0.1:${server.localPort}").commit()
            try {
                val origin = launch()
                click(origin, "Settings")
                withAccount(origin, "Account (dev)") { page ->
                    click(page, "Create account")
                    fillAuth(page, "INVALID", "fixture-passphrase", "fixture")
                    click(page, "Create account")
                    assertText(page, "Use 1–64 lowercase letters, digits, _ or -.")
                    assertNull(paths.poll())

                    fillAuth(page, "demo", "fixture-passphrase", "fixture")
                    val messages = listOf(
                        400 to "Invalid username or password.",
                        403 to "Invite unavailable for this username",
                        429 to "Too many attempts. Try again in five minutes.",
                    )
                    for ((status, message) in messages) {
                        responseStatus.set(status)
                        click(page, "Create account")
                        assertEquals("/koel.cloud.v1.AuthService/RegisterWithInvite", paths.poll(5, TimeUnit.SECONDS))
                        waitForText(page, message)
                    }

                    click(page, "Back to sign in")
                    responseStatus.set(401)
                    fillAuth(page, "demo", "fixture-passphrase")
                    click(page, "Sign in to Koelony")
                    assertEquals("/koel.cloud.v1.AuthService/SignInWithPassword", paths.poll(5, TimeUnit.SECONDS))
                    waitForText(page, "Invalid credentials")
                }
            } finally {
                prefs.edit().putString("api", originalApi).commit()
                server.close()
                thread.join(5_000)
            }
        }
    }

    private fun fillAuth(page: Activity, username: String, password: String, invite: String? = null) {
        runner.runOnMainSync {
            val tree = page.window.decorView
            (text(tree, "Username") as EditText).setText(username)
            (text(tree, "Password") as EditText).setText(password)
            if (invite != null) (text(tree, "Invite code") as EditText).setText(invite)
        }
    }

    private fun waitForText(page: Activity, copy: String) {
        val deadline = SystemClock.uptimeMillis() + 5_000L
        while (SystemClock.uptimeMillis() < deadline) {
            var found = false
            runner.runOnMainSync { found = text(page.window.decorView, copy) != null }
            if (found) return
            SystemClock.sleep(25)
        }
        assertText(page, copy)
    }

    private fun launch(route: String? = null): Activity {
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (route != null) intent.putExtra(MainActivity.EXTRA_OPEN, route)
        return runner.startActivitySync(intent).also { main = it }
    }

    private fun withAccount(origin: Activity, link: String, check: (Activity) -> Unit) {
        val monitor = runner.addMonitor("dev.munia.android.AccountActivity", null, false)
        try {
            click(origin, link)
            val page = requireNotNull(runner.waitForMonitorWithTimeout(monitor, 5_000))
            account = page
            runner.waitForIdleSync()
            check(page)
            runner.waitForIdleSync()
        } finally {
            runner.removeMonitor(monitor)
        }
    }

    private fun click(activity: Activity, copy: String) {
        runner.runOnMainSync { requireNotNull(text(activity.window.decorView, copy, clickable = true)).performClick() }
        runner.waitForIdleSync()
    }

    private fun assertText(activity: Activity, copy: String) {
        runner.runOnMainSync { assertNotNull(copy, text(activity.window.decorView, copy)) }
    }

    private fun text(view: View, copy: String, clickable: Boolean = false): TextView? {
        if (view is TextView && (!clickable || view.isClickable) &&
            (view.text.toString() == copy || (view is EditText && view.contentDescription == copy))
        ) return view
        if (view is ViewGroup) {
            repeat(view.childCount) { index ->
                text(view.getChildAt(index), copy, clickable)?.let { return it }
            }
        }
        return null
    }
}
