package dev.munia.android

import android.content.Intent
import android.graphics.Rect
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
    private val component get() = "${context.packageName}/.MuniaKeyboard"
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

    @Test fun stepsRenderAndTickAsTheUserGoes() {
        shell("ime disable $component")
        val guide = openGuide()
        onMain {
            for (title in listOf("Enable Munia Keyboard", "Tap the practice field below",
                    "Switch to Munia Keyboard", "Tap Dictate and speak")) {
                assertNotNull("Missing step $title", text(guide, title))
            }
            assertEquals("Step 1", step(guide, "Enable Munia Keyboard").stateDescription)
            assertEquals("Step 2", step(guide, "Tap the practice field below").stateDescription)
            assertTrue(text(guide, "Enable Munia")!!.isShown)
            assertNotNull(text(guide, "Translate needs Munia for Mac with translation turned on (coming soon)."))
            // The guide teaches the keyboard only: no in-app recording or per-mode guides.
            assertNull(text(guide, "Dictate"))
            assertNull(text(guide, "Open Dictate guide"))
            assertNull(text(guide, "Open Translate guide"))
        }

        shell("ime enable $component")
        shell("ime set $component")
        // Once Munia is enabled and selected, the enable step goes and the rest renumber.
        waitFor("enable step hidden") { !step(guide, "Enable Munia Keyboard").isShown }
        waitFor("tap step renumbered") { step(guide, "Tap the practice field below").stateDescription == "Step 1" }

        onMain { field(guide).let { it.requestRectangleOnScreen(Rect(0, 0, it.width, it.height), true) } }
        runner.waitForIdleSync()
        tap(field(guide))
        waitFor("field focused") { step(guide, "Tap the practice field below").stateDescription == "Step 1, done" }
        waitFor("Munia Keyboard up") { step(guide, "Switch to Munia Keyboard").stateDescription == "Step 2, done" }
        onMain { field(guide).text.append("Hello from Munia") }
        waitFor("text arrived") { step(guide, "Tap Dictate and speak").stateDescription == "Step 3, done" }

        onMain { text(guide, "Clear")!!.performClick() }
        onMain {
            assertEquals("", field(guide).text.toString())
            assertEquals("Step 3", step(guide, "Tap Dictate and speak").stateDescription)
        }
    }

    @Test fun illustrationIsStaticWhenAnimationsAreOff() {
        shell("settings put global animator_duration_scale 0")
        val guide = openGuide()
        waitFor("animations off in the app") { !android.animation.ValueAnimator.areAnimatorsEnabled() }
        waitFor("static illustration") { !art(guide).animating }
        onMain {
            assertFalse(art(guide).contentDescription.isNullOrBlank())
            assertNotNull(text(guide, "Tap the field, switch to Munia Keyboard, then tap Dictate."))
        }

        shell("settings put global animator_duration_scale 1")
        waitFor("looping illustration") { art(guide).animating }
    }

    private fun openGuide(): MainActivity {
        val opened = runner.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
        activity = opened
        onMain { text(opened, "Open keyboard guide")!!.performClick() }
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

    /** A step's row: the title sits in the body column, beside the number badge. */
    private fun step(activity: MainActivity, title: String) = text(activity, title)!!.parent.parent as View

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
