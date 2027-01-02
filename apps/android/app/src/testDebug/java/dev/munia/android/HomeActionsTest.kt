package dev.munia.android

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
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
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HomeActionsTest {
    private val app = RuntimeEnvironment.getApplication()

    @Before fun reset() {
        setAccessibilityEnabled(false)
        VoicePreferences(app).floatingBubbleEnabled = false
        app.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("main-navigation", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("speech_setup", Context.MODE_PRIVATE).edit().clear().commit()
        ShadowToast.reset()
        ShadowAlertDialog.reset()
    }

    private fun setAccessibilityEnabled(enabled: Boolean, notify: Boolean = false) {
        Settings.Secure.putInt(app.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, if (enabled) 1 else 0)
        Settings.Secure.putString(
            app.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            if (enabled) "${app.packageName}/${FloatingBubbleContract.SERVICE_CLASS_NAME}" else "",
        )
        if (notify) {
            app.contentResolver.notifyChange(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                null,
            )
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
        }
    }

    private fun texts(view: View): List<String> =
        descendants(view).filterIsInstance<TextView>().filter { it.visibility == View.VISIBLE }
            .map { it.text.toString() }.toList()

    private fun rowByDescriptionPrefix(root: View, prefix: String): View =
        descendants(root).first { it.contentDescription?.toString()?.startsWith(prefix) == true }

    private fun launchHome(ready: Boolean = false) = run {
        app.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("complete", true).commit()
        if (ready) {
            shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
            SpeechSetup(app).relay = fixturePairing
        }
        val state = Bundle().apply {
            putString("screen", "HOME")
            putBoolean("birdLanded", true)
        }
        Robolectric.buildActivity(MainActivity::class.java).create(state).start().resume().visible()
    }

    @Test fun actionCardUpdatesActiveStateAndSetsAccessibilitySemantics() {
        val ui = ContextThemeWrapper(app, R.style.Theme_Munia)
        var bubbleTaps = 0
        val actions = HomeActions(ui, onFloatingBubbleClick = { bubbleTaps++ })

        val initialTexts = texts(actions.view)
        assertTrue("Use in any app" in initialTexts)
        assertTrue("Open floating bubble" in initialTexts)
        assertTrue("Dictate over any keyboard" in initialTexts)
        assertTrue("Off" in initialTexts)

        val bubbleRow = rowByDescriptionPrefix(actions.view, "Open floating bubble")
        assertTrue(bubbleRow.minimumHeight >= ui.dp(MIN_TOUCH_DP))
        assertEquals("Off", bubbleRow.stateDescription)

        val bubbleInfo = AccessibilityNodeInfo()
        bubbleRow.onInitializeAccessibilityNodeInfo(bubbleInfo)
        assertEquals(Button::class.java.name, bubbleInfo.className)

        actions.updateFloatingBubble(true)
        val activeTexts = texts(actions.view)
        assertTrue("Close floating bubble" in activeTexts)
        assertTrue("Active · Appears in text fields" in activeTexts)
        assertTrue("On" in activeTexts)
        assertFalse("Off" in activeTexts)
        assertEquals("On", bubbleRow.stateDescription)
        assertEquals("Close floating bubble, Active, appears in text fields", bubbleRow.contentDescription)

        assertTrue(bubbleRow.performClick())
        assertEquals(1, bubbleTaps)

        actions.updateFloatingBubble(false)
        assertEquals("Off", bubbleRow.stateDescription)
        assertTrue("Open floating bubble" in texts(actions.view))
    }

    @Test fun cloudOffHomeLeavesMinimalHeadingUntouched() {
        assumeFalse(BuildConfig.CLOUD_INTEGRATION)
        launchHome(ready = false).use { controller ->
            val decor = controller.get().window.decorView
            val shown = texts(decor)
            assertTrue("Home" in shown)
            assertFalse("Use in any app" in shown)
            assertFalse("Open floating bubble" in shown)
        }
    }

    @Test fun setupIncompleteShowsTheBubbleBelowTheReminder() {
        assumeTrue(BuildConfig.CLOUD_INTEGRATION)
        launchHome(ready = false).use { controller ->
            val activity = controller.get()
            val decor = activity.window.decorView
            val shown = texts(decor)
            assertTrue("Allow microphone access" in shown)
            assertTrue("Open floating bubble" in shown)
            assertTrue(shown.indexOf("Allow microphone access") < shown.indexOf("Use in any app"))
        }
    }

    @Test fun readyHomeTogglesFloatingBubbleWhenAccessibilityIsGrantedAndShowsToast() {
        assumeTrue(BuildConfig.CLOUD_INTEGRATION)
        setAccessibilityEnabled(true)
        launchHome(ready = true).use { controller ->
            val activity = controller.get()
            val decor = activity.window.decorView
            assertTrue("Open floating bubble" in texts(decor))

            val bubbleRow = rowByDescriptionPrefix(decor, "Open floating bubble")
            assertTrue(bubbleRow.performClick())
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(VoicePreferences(app).floatingBubbleEnabled)
            assertNull(ShadowAlertDialog.getLatestAlertDialog())
            assertNull(shadowOf(activity).nextStartedActivity)
            assertTrue("Close floating bubble" in texts(decor))
            assertTrue("Active · Appears in text fields" in texts(decor))
            assertEquals("On", bubbleRow.stateDescription)
            assertEquals("Floating bubble is on. Tap any text field to use it.", ShadowToast.getTextOfLatestToast())

            ShadowToast.reset()
            assertTrue(bubbleRow.performClick())
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(VoicePreferences(app).floatingBubbleEnabled)
            assertTrue("Open floating bubble" in texts(decor))
            assertEquals("Off", bubbleRow.stateDescription)
            assertNull(ShadowToast.getTextOfLatestToast())
        }
    }

    @Test fun readyHomeShowsProminentDisclosureWhenAccessibilityIsOffAndReconcilesOnResume() {
        assumeTrue(BuildConfig.CLOUD_INTEGRATION)
        launchHome(ready = true).use { controller ->
            val activity = controller.get()
            val decor = activity.window.decorView
            val bubbleRow = rowByDescriptionPrefix(decor, "Open floating bubble")

            assertTrue(bubbleRow.performClick())
            val dialog = ShadowAlertDialog.getLatestAlertDialog() as AlertDialog
            assertTrue(dialog.isShowing)
            assertEquals(accessibilityDisclosure(activity), shadowOf(dialog).message.toString())
            assertNull(shadowOf(activity).nextStartedActivity)

            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(dialog.isShowing)
            assertNull(shadowOf(activity).nextStartedActivity)
            assertFalse(VoicePreferences(app).floatingBubbleEnabled)
            assertEquals("Off", bubbleRow.stateDescription)

            assertTrue(bubbleRow.performClick())
            val secondDialog = ShadowAlertDialog.getLatestAlertDialog() as AlertDialog
            assertTrue(secondDialog.isShowing)
            secondDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            val started = shadowOf(activity).nextStartedActivity
            assertNotNull(started)
            assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, started.action)
            assertTrue(VoicePreferences(app).floatingBubbleEnabled)

            // Returning without turning Accessibility on resets the preference and keeps Home OFF.
            controller.pause().resume()
            assertFalse(VoicePreferences(app).floatingBubbleEnabled)
            assertEquals("Off", bubbleRow.stateDescription)

            // Returning after turning Accessibility on activates Home immediately.
            assertTrue(bubbleRow.performClick())
            (ShadowAlertDialog.getLatestAlertDialog() as AlertDialog)
                .getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            controller.pause()
            setAccessibilityEnabled(true)
            controller.resume()
            assertTrue(VoicePreferences(app).floatingBubbleEnabled)
            assertEquals("On", bubbleRow.stateDescription)
            assertTrue("Close floating bubble" in texts(decor))
        }
    }

    @Test fun readyHomeSyncsLiveWithPreferenceAndAccessibilityChanges() {
        assumeTrue(BuildConfig.CLOUD_INTEGRATION)
        setAccessibilityEnabled(true)
        launchHome(ready = true).use { controller ->
            val decor = controller.get().window.decorView
            val bubbleRow = rowByDescriptionPrefix(decor, "Open floating bubble")
            assertEquals("Off", bubbleRow.stateDescription)

            VoicePreferences(app).floatingBubbleEnabled = true
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("On", bubbleRow.stateDescription)
            assertTrue("Close floating bubble" in texts(decor))

            VoicePreferences(app).floatingBubbleEnabled = false
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Off", bubbleRow.stateDescription)
            assertTrue("Open floating bubble" in texts(decor))

            VoicePreferences(app).floatingBubbleEnabled = true
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("On", bubbleRow.stateDescription)

            setAccessibilityEnabled(false, notify = true)
            assertEquals("Off", bubbleRow.stateDescription)
            assertTrue("Open floating bubble" in texts(decor))
        }
    }

    @Test fun blockedVoicePracticeHidesTheActionCardAndRestoresWhenUnblocked() {
        assumeTrue(BuildConfig.CLOUD_INTEGRATION)
        launchHome(ready = true).use { controller ->
            val activity = controller.get()
            val decor = activity.window.decorView
            val homeHealthField = MainActivity::class.java.getDeclaredField("homeHealth").apply {
                isAccessible = true
            }
            @Suppress("UNCHECKED_CAST")
            val homeHealth = checkNotNull(homeHealthField.get(activity) as? ((HealthNotice?) -> Unit))

            val heading = descendants(decor).filterIsInstance<TextView>()
                .first { it.text.toString() == "Use in any app" }
            val bubbleLabel = descendants(decor).filterIsInstance<TextView>()
                .first { it.text.toString() == "Open floating bubble" }

            homeHealth(null)
            assertTrue(bubbleLabel.isShown)
            assertTrue(heading.isShown)

            homeHealth(HealthNotice("Can't connect to host", "Check Settings.", error = true, needsSetup = true))
            assertFalse(bubbleLabel.isShown)
            assertFalse(heading.isShown)

            homeHealth(null)
            assertTrue(bubbleLabel.isShown)
            assertTrue(heading.isShown)
        }
    }

    private fun click(root: View, text: String) {
        val label = descendants(root).filterIsInstance<TextView>().first { it.text.toString() == text }
        val target = generateSequence<View>(label) { it.parent as? View }.first { it.isClickable }
        assertTrue(target.performClick())
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun holdToTalkRowOpensItsGuideAndIsNewOnlyUntilThen() {
        assumeTrue(BuildConfig.CLOUD_INTEGRATION)
        launchHome(ready = true).use { controller ->
            val activity = controller.get()
            val decor = activity.window.decorView
            assertTrue("New" in texts(decor))

            click(decor, "Type as you talk, in any app")
            assertTrue(activity.getString(R.string.hold_to_talk_guide_talk_detail) in texts(decor))
            assertTrue("In Settings → Floating bubble, turn on Hold-to-Talk with polishing. " +
                "Munia then tidies the whole text when you let go." in texts(decor))
            // One page on its own: no step count, page dots or way to skip a tour.
            assertFalse(activity.getString(R.string.onboarding_step, OnboardingStep.HOLD.number) in texts(decor))
            assertFalse(activity.getString(R.string.onboarding_skip_guide) in texts(decor))
            assertFalse("Use in any app" in texts(decor))

            click(decor, "Home")
            assertTrue("Use in any app" in texts(decor))
            assertFalse("New" in texts(decor))
            assertFalse(VoicePreferences(app).floatingBubbleEnabled)
        }
    }

    @Test fun holdGuideTurnsOnTheBubbleOrJustCloses() {
        assumeTrue(BuildConfig.CLOUD_INTEGRATION)
        setAccessibilityEnabled(true)
        launchHome(ready = true).use { controller ->
            val decor = controller.get().window.decorView
            click(decor, "Type as you talk, in any app")
            click(decor, "Open floating bubble")
            assertTrue(VoicePreferences(app).floatingBubbleEnabled)
            assertTrue("Close floating bubble" in texts(decor))

            click(decor, "Type as you talk, in any app")
            click(decor, "Done")
            assertTrue(VoicePreferences(app).floatingBubbleEnabled)
            assertTrue("Use in any app" in texts(decor))
        }
    }

    @Test fun completeGuideGoesThroughEveryPageThenTurnsOnTheBubble() {
        assumeTrue(BuildConfig.CLOUD_INTEGRATION)
        setAccessibilityEnabled(true)
        launchHome(ready = true).use { controller ->
            val decor = controller.get().window.decorView
            click(decor, "Complete guide")
            assertFalse("Skip guide" in texts(decor))
            for (title in listOf("Talk with the bubble", "Hold to talk", "Swipe for more actions", "Move the bubble")) {
                assertTrue(title, title in texts(decor))
                click(decor, "Next")
            }
            assertTrue("When something goes wrong" in texts(decor))
            assertFalse("Next" in texts(decor))
            click(decor, "Open floating bubble")
            assertTrue(VoicePreferences(app).floatingBubbleEnabled)
            assertTrue("Use in any app" in texts(decor))
            assertFalse("New" in texts(decor))

            click(decor, "Complete guide")
            click(decor, "Home")
            assertTrue("Use in any app" in texts(decor))
        }
    }

    @Test fun onlyTestServicesShowTheDevLabel() {
        assumeTrue(BuildConfig.CLOUD_INTEGRATION)
        launchHome(ready = true).use { controller ->
            val activity = controller.get()
            assertEquals(serviceNotice(activity) != null, "Dev" in texts(activity.window.decorView))
        }
    }

    @Test fun whatsNewLinksToTheHoldGuide() {
        assumeTrue(BuildConfig.CLOUD_INTEGRATION)
        launchHome(ready = true).use { controller ->
            val activity = controller.get()
            val decor = activity.window.decorView
            val guide = activity.getString(R.string.hold_to_talk_guide_talk_detail)
            click(decor, activity.getString(R.string.news_hold_guide))
            assertTrue(guide in texts(decor))
            click(decor, "Home")

            val older = descendants(decor).first { it.contentDescription == activity.getString(R.string.news_older) }
            while (activity.getString(R.string.news_hold) !in texts(decor)) assertTrue(older.isEnabled && older.performClick())
            click(decor, activity.getString(R.string.news_hold))
            assertTrue(guide in texts(decor))
            assertFalse(descendants(decor).filterIsInstance<TextView>()
                .any { it.text.toString() == activity.getString(R.string.news_home) })
        }
    }
}
