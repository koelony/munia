package dev.munia.android

import android.content.ComponentName
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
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

/** The single keyboard guide: its steps, their live ✓ states, and the illustration's reduced motion. */
class KeyboardGuideTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context get() = runner.targetContext
    private val component get() = ComponentName(context, MuniaKeyboard::class.java).flattenToShortString()
    private var previousIme: String? = null
    private var previouslyEnabled = false
    private var previousScale: String? = null
    private var activity: MainActivity? = null

    @Before fun remember() {
        previousIme = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        previouslyEnabled = context.getSystemService(InputMethodManager::class.java)
            .enabledInputMethodList.any { it.id == component }
        previousScale = shell("settings get global animator_duration_scale").trim()
    }

    @After fun restore() {
        activity?.let { runner.runOnMainSync { it.finish() } }
        when (val scale = previousScale) {
            null, "", "null" -> shell("settings delete global animator_duration_scale")
            else -> if (scale.matches(Regex("[0-9.]+"))) shell("settings put global animator_duration_scale $scale")
        }
        if (previouslyEnabled) shell("ime enable $component")
        previousIme?.takeIf { it.matches(Regex("[a-zA-Z0-9_./]+")) }?.let { shell("ime set $it") }
        if (!previouslyEnabled) shell("ime disable $component")
    }

    @Test fun advancesOneStepAtATimeAndCanRestart() {
        shell("ime disable $component")
        val guide = openGuide()
        fun expect(current: KeyboardGuideStep, number: String) {
            waitFor(current.title) { text(guide, current.title) != null && text(guide, number) != null }
            onMain {
                KeyboardGuideStep.entries.filter { it != current }.forEach { assertNull(text(guide, it.title)) }
            }
        }
        expect(KeyboardGuideStep.ENABLE, "Step 1 of 4")
        shell("ime enable $component")
        expect(KeyboardGuideStep.TAP, "Step 1 of 3")
        onMain {
            val bounds = android.graphics.Rect()
            assertTrue(field(guide).getGlobalVisibleRect(bounds))
            assertEquals(field(guide).height, bounds.height())
        }
        tap(field(guide))
        expect(KeyboardGuideStep.SWITCH, "Step 2 of 3")
        shell("ime set $component")
        expect(KeyboardGuideStep.SPEAK, "Step 3 of 3")
        onMain {
            assertFalse(art(guide).isShown)
            field(guide).text.append("Hello from Munia")
        }
        expect(KeyboardGuideStep.FINISHED, "Practice complete")
        onMain { text(guide, "Practise again")!!.performClick() }
        expect(KeyboardGuideStep.TAP, "Step 1 of 3")
        onMain {
            assertEquals("Hello from Munia", field(guide).text.toString())
            text(guide, "Clear")!!.performClick()
            assertEquals("", field(guide).text.toString())
        }
    }

    @Test fun alreadyEnabledStartsAtFieldAndAllowsManualNavigation() {
        shell("ime enable $component")
        val guide = openGuide()
        onMain {
            assertNotNull(text(guide, "Step 1 of 3"))
            text(guide, "Skip")!!.performClick()
            assertNotNull(text(guide, KeyboardGuideStep.SWITCH.title))
            text(guide, "Back")!!.performClick()
            assertNotNull(text(guide, KeyboardGuideStep.TAP.title))
            repeat(3) { text(guide, "Skip")!!.performClick() }
            assertNotNull(text(guide, KeyboardGuideStep.FINISHED.title))
        }
    }

    @Test fun illustrationIsStaticWhenAnimationsAreOff() {
        shell("settings put global animator_duration_scale 0")
        val guide = openGuide()
        waitFor("animations off in the app") { !android.animation.ValueAnimator.areAnimatorsEnabled() }
        waitFor("static illustration") { !art(guide).animating }
        onMain {
            assertFalse(art(guide).contentDescription.isNullOrBlank())
            assertTrue(art(guide).isShown)
        }

        shell("settings put global animator_duration_scale 1")
        waitFor("looping illustration") { art(guide).animating }
    }

    private fun openGuide(): MainActivity {
        val opened = runner.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        activity = opened
        onMain {
            views(opened).firstOrNull { it.isClickable && it.contentDescription == "Home" }?.performClick()
            val open = text(opened, "Open keyboard guide")
                ?: views(opened).first { it.isClickable && it.contentDescription == "Enable Munia Keyboard" }
            check(open.performClick())
        }
        runner.waitForIdleSync()
        return opened
    }

    private fun onMain(block: () -> Unit) = runner.runOnMainSync(block)

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < deadline) {
            var met = false
            runner.runOnMainSync { met = condition() }
            if (met) return
            SystemClock.sleep(50)
        }
        error("Timed out waiting for $what")
    }

    private fun views(activity: MainActivity): List<View> {
        val found = mutableListOf<View>()
        fun walk(view: View) {
            found += view
            if (view is ViewGroup) for (index in 0 until view.childCount) walk(view.getChildAt(index))
        }
        walk(activity.window.decorView)
        return found
    }

    private fun text(activity: MainActivity, copy: String) =
        views(activity).firstOrNull { it is TextView && it !is EditText && it.text.toString() == copy } as TextView?

    private fun field(activity: MainActivity) =
        views(activity).first { it is EditText && it.contentDescription == "Practice field" } as EditText

    private fun art(activity: MainActivity) = views(activity).first { it is KeyboardGuideArt } as KeyboardGuideArt

    private fun tap(view: View) {
        val location = IntArray(2)
        runner.runOnMainSync {
            view.getLocationOnScreen(location)
            location[0] += view.width / 2
            location[1] += view.height / 2
        }
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                location[0].toFloat(), location[1].toFloat(), 0)
            try {
                runner.sendPointerSync(event)
            } finally {
                event.recycle()
            }
        }
    }

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(runner.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }
}
