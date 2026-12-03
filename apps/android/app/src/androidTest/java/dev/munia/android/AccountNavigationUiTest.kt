package dev.munia.android

import android.app.Activity
import android.app.Instrumentation.ActivityMonitor
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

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
        runner.runOnMainSync { requireNotNull(text(activity.window.decorView, copy)).performClick() }
        runner.waitForIdleSync()
    }

    private fun assertText(activity: Activity, copy: String) {
        runner.runOnMainSync { assertNotNull(copy, text(activity.window.decorView, copy)) }
    }

    private fun text(view: View, copy: String): TextView? {
        if (view is TextView && view.text.toString() == copy) return view
        if (view is ViewGroup) {
            repeat(view.childCount) { index ->
                text(view.getChildAt(index), copy)?.let { return it }
            }
        }
        return null
    }
}
