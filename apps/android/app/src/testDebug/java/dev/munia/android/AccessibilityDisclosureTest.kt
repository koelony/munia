package dev.munia.android

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.os.Bundle
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.Switch
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowLooper

/**
 * Google Play's AccessibilityService policy: a prominent disclosure that says what the bubble reads and that
 * it stays on the device, shown before Android's settings open, with a way to decline.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AccessibilityDisclosureTest {
    private val app = RuntimeEnvironment.getApplication()

    @Before fun reset() {
        Settings.Secure.putInt(app.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "")
        VoicePreferences(app).floatingBubbleEnabled = false
        app.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("main-navigation", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) repeat(view.childCount) { yieldAll(descendants(view.getChildAt(it))) }
    }

    private fun accessPage(actions: MutableList<OnboardingAction> = mutableListOf()): View {
        val ui = ContextThemeWrapper(app, R.style.Theme_Munia)
        return OnboardingView(ui, OnboardingPageState(OnboardingStep.ACCESS), act = { actions.add(it) }).build()
    }

    @Test fun onboardingShowsTheDisclosureAndADeclineBeforeOpeningSettings() {
        val actions = mutableListOf<OnboardingAction>()
        val all = descendants(accessPage(actions)).filterIsInstance<TextView>().toList()
        val text = all.map { it.text.toString() }
        val disclosure = listOf(
            app.getString(R.string.floating_settings_access_explanation),
            "This text stays on your device.",
            "Munia never reads password fields.",
        )
        disclosure.forEach { assertTrue(it, it in text) }
        // The disclosure reads first, then the steps; both choices sit at the bottom.
        assertTrue(text.indexOf(disclosure.last()) < text.indexOf("1. Open Accessibility settings"))
        assertTrue("2. Tap Munia Floating Bubble" in text)
        val notNow = all.single { it.text == "Not now" }
        val open = all.single { it.text == "Open Accessibility settings" }
        assertTrue(notNow.isClickable && open.isClickable)
        notNow.performClick()
        open.performClick()
        assertEquals(listOf(OnboardingAction.SECONDARY, OnboardingAction.PRIMARY), actions)
    }

    @Config(qualifiers = "zh-rHK")
    @Test fun theDisclosureIsInHongKongChinese() {
        val text = descendants(accessPage()).filterIsInstance<TextView>().map { it.text.toString() }.toList()
        listOf("允許使用無障礙功能", "呢啲文字只會留喺你部裝置。", "Munia 永遠唔會讀取密碼欄位。", "暫時唔使", "開啟無障礙功能設定",
            "2. 撳「Munia Floating Bubble」").forEach { assertTrue(it, it in text) }
        assertTrue(accessibilityDisclosure(app).contains("呢啲文字只會留喺你部裝置。"))
    }

    @Test fun notNowInOnboardingSkipsTheBubbleAndOpensNothing() {
        assumeTrue(BuildConfig.FLOATING_BUBBLE)
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val onboarding = app.getSharedPreferences("onboarding", Context.MODE_PRIVATE)
        onboarding.edit().putString("path", "MICROPHONE,DIRECT,INPUT,ACCESS").putBoolean("bubble", true).commit()
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            fun shown(text: String) = descendants(activity.window.decorView)
                .filterIsInstance<TextView>().firstOrNull { it.isShown && it.text.toString() == text }
            assertNotNull(shown("This text stays on your device."))
            assertTrue(checkNotNull(shown("Not now")).performClick())
            ShadowLooper.idleMainLooper()
            assertNull(shadowOf(activity).nextStartedActivity)
            assertNotNull(shown("You’re ready"))
            assertFalse(onboarding.getBoolean("bubble", true))
            assertFalse("ACCESS" in onboarding.getString("path", "").orEmpty().split(','))
            assertFalse(VoicePreferences(app).floatingBubbleEnabled)
        }
    }

    @Test fun settingsShowsTheSameDisclosureAndNotNowKeepsTheBubbleOff() {
        assumeTrue(BuildConfig.FLOATING_BUBBLE)
        app.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("complete", true).commit()
        val bundle = Bundle().apply {
            putString("screen", "SETTINGS")
            putBoolean("birdLanded", true)
        }
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.create(bundle).start().resume().visible().get()
            val toggle = descendants(activity.window.decorView).filterIsInstance<Switch>()
                .single { it.contentDescription == "Show bubble" }
            toggle.performClick()
            val dialog = ShadowAlertDialog.getLatestAlertDialog() as AlertDialog
            assertTrue(dialog.isShowing)
            assertEquals(accessibilityDisclosure(activity), shadowOf(dialog).message.toString())
            assertTrue(shadowOf(dialog).message.contains("This text stays on your device."))
            // Nothing opens until the user chooses.
            assertNull(shadowOf(activity).nextStartedActivity)
            val notNow = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            assertEquals("Not now", notNow.text.toString())
            notNow.performClick()
            ShadowLooper.idleMainLooper()
            assertFalse(dialog.isShowing)
            assertNull(shadowOf(activity).nextStartedActivity)
            assertFalse(toggle.isChecked)
            assertFalse(VoicePreferences(app).floatingBubbleEnabled)
            assertEquals("Open Accessibility settings", dialog.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        }
    }
}
