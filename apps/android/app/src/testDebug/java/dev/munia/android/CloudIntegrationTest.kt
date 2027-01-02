package dev.munia.android

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

internal val fixturePairing = RelayDevice("192.168.1.2:1234", "b".repeat(64))

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CloudIntegrationTest {
    private val app = RuntimeEnvironment.getApplication()

    @Test fun manifestAndAccountClientMatchTheBuild() {
        val enabled = BuildConfig.CLOUD_INTEGRATION
        val info = app.packageManager.getPackageInfo(app.packageName,
            PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES or PackageManager.GET_PERMISSIONS)
        assertEquals(enabled, Manifest.permission.INTERNET in info.requestedPermissions.orEmpty())
        assertEquals(enabled, Manifest.permission.CAMERA in info.requestedPermissions.orEmpty())
        assertFalse(info.services.orEmpty().any { it.permission == Manifest.permission.BIND_INPUT_METHOD })
        assertEquals(enabled, info.services.orEmpty().any { it.name.endsWith(".CloudStayConnectedService") })
        val bubble = info.services.orEmpty().find { it.name == FloatingBubbleContract.SERVICE_CLASS_NAME }
        val mic = info.services.orEmpty().find { it.name == FloatingMicForegroundService::class.java.name }
        assertEquals(enabled, bubble != null)
        assertEquals(enabled, mic != null)
        if (enabled) {
            assertEquals(Manifest.permission.BIND_ACCESSIBILITY_SERVICE, checkNotNull(bubble).permission)
            assertFalse(checkNotNull(mic).exported)
        }
        assertEquals(enabled, info.activities.orEmpty().any { it.name.endsWith(".RelayQrActivity") })
        assertEquals(enabled, runCatching {
            Class.forName("dev.munia.android.DictionarySync", false, javaClass.classLoader)
        }.isSuccess)
        assertEquals(enabled, runCatching {
            Class.forName("dev.munia.android.MembershipCard", false, javaClass.classLoader)
        }.isSuccess)
        assertEquals(enabled, runCatching {
            Class.forName("dev.munia.android.HostedHostTransport", false, javaClass.classLoader)
        }.isSuccess)
        assertEquals(enabled, runCatching {
            Class.forName("dev.munia.android.AccountService", false, javaClass.classLoader)
        }.isSuccess)
    }

    @Test fun theBuildControlsTheAccountTabAndStoredSpeechRoute() {
        val navigation = app.getSharedPreferences("main-navigation", Context.MODE_PRIVATE)
        navigation.edit().putString("tab", "ACCOUNT").commit()
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("munia-preview://account"))
        if (!BuildConfig.CLOUD_INTEGRATION) {
            app.getSharedPreferences("account-dev", Context.MODE_PRIVATE).edit()
                .putString("token", "fixture-session").putBoolean("stay-connected", true).commit()
            VoicePreferences(app).floatingBubbleEnabled = true
            val saved = fixturePairing
            app.getSharedPreferences("speech_setup", Context.MODE_PRIVATE).edit()
                .putString("relay", saved.toJson()).commit()
            assertNull(SpeechSetup(app).relay)
            assertFalse(RelayNative.available)
        }
        Robolectric.buildActivity(MainActivity::class.java, intent).use { controller ->
            // The disabled case exercises real startup with previous settings. The enabled
            // case mounts navigation without starting a saved-session check.
            controller.create()
            if (!BuildConfig.CLOUD_INTEGRATION) controller.start().resume()
            val decor = controller.get().window.decorView
            assertEquals(BuildConfig.CLOUD_INTEGRATION, views(decor).any { it.contentDescription == "Account" })
            assertTrue(views(decor).any { it.contentDescription == "Dictionary" })
            assertEquals(!BuildConfig.CLOUD_INTEGRATION,
                views(decor).filterIsInstance<TextView>().any { it.text == "Home" })
            val settings = views(decor).first { it.contentDescription == "Settings" }
            settings.performClick()
            val settingsLabels = views(decor).filterIsInstance<TextView>().map { it.text.toString() }.toSet()
            assertEquals(BuildConfig.CLOUD_INTEGRATION, "Devices" in settingsLabels)
            assertEquals(BuildConfig.CLOUD_INTEGRATION, app.getString(R.string.floating_settings_title) in settingsLabels)
            if (!BuildConfig.CLOUD_INTEGRATION) assertTrue(VoicePreferences(app).floatingBubbleEnabled)
            assertFalse("Keyboard" in settingsLabels)
            assertFalse("Dictionary" in settingsLabels)
            assertTrue("Appearance" in settingsLabels)
        }
    }

    private fun views(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) yieldAll(views(view.getChildAt(index)))
        }
    }
}
