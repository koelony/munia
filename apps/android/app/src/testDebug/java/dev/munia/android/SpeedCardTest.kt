package dev.munia.android

import android.app.AlertDialog
import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.assertEquals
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeedCardTest {
    private val app = RuntimeEnvironment.getApplication()
    private val stats = SpeedStats(app)
    private val notes = "com.example.notes"

    @Before fun clear() {
        app.getSharedPreferences("speed_stats", Context.MODE_PRIVATE).edit().clear().commit()
        ShadowAlertDialog.reset()
    }

    private fun ui() = ContextThemeWrapper(app, R.style.Theme_Munia)

    private fun descendants(view: View): Sequence<View> = sequence {
        if (view.visibility != View.VISIBLE) return@sequence
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun texts(view: View) = descendants(view).filterIsInstance<TextView>().map { it.text.toString() }.toList()

    private fun tap(root: View, label: String) {
        assertTrue(descendants(root).filterIsInstance<Button>().first { it.text.toString() == label }.performClick())
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun home() = activity("HOME")

    private fun activity(screen: String) = run {
        app.getSharedPreferences("onboarding", Context.MODE_PRIVATE).edit().putBoolean("complete", true).commit()
        val state = Bundle().apply {
            putString("screen", screen)
            putBoolean("birdLanded", true)
        }
        Robolectric.buildActivity(MainActivity::class.java).create(state).start().resume().visible()
    }

    private fun speak(words: Int, ms: Long) = stats.addDictation(List(words) { "word" }.joinToString(" "), ms, notes)

    // Totals

    @Test fun addsUpInsertedResultsAndKeepsOnlyNumbers() {
        stats.addDictation("Hello there, 你好。", 4_000, notes)
        stats.addDictation("See you", 2_500, null)
        // A new instance reads what the bubble stored, as after a restart.
        assertEquals(SpeedTotals(words = 6, speakingMs = 6_500), SpeedStats(app).totals)
        val stored = app.getSharedPreferences("speed_stats", Context.MODE_PRIVATE).all
        assertEquals(setOf("words", "speaking-ms"), stored.keys)
        assertTrue(stored.values.all { it is Number })
    }

    @Test fun practiceEmptyTextAndMissingTimeDoNotCount() {
        stats.addDictation("Practice in Munia's own field", 4_000, app.packageName)
        stats.addDictation("", 4_000, notes)
        stats.addDictation(" … ", 4_000, notes)
        stats.addDictation("No recording", 0, notes)
        assertEquals(SpeedTotals(), stats.totals)
    }

    @Test fun resetClearsEverythingIncludingAnOldTypingTest() {
        app.getSharedPreferences("speed_stats", Context.MODE_PRIVATE).edit().putLong("typing-ms", 30_000).commit()
        speak(30, 12_000)
        stats.reset()
        assertEquals(SpeedTotals(), SpeedStats(app).totals)
        assertTrue(app.getSharedPreferences("speed_stats", Context.MODE_PRIVATE).all.isEmpty())
    }

    // Card

    @Test fun emptyCardSaysWhatCountsAndOffersNoReset() {
        val shown = texts(SpeedCard(ui(), stats).view)
        assertEquals(listOf("Words and speed", EMPTY), shown)
    }

    @Test fun cardShowsTheSpeedOnlyOnceItIsKnown() {
        val card = SpeedCard(ui(), stats)
        speak(1, 500)
        card.refresh()
        assertEquals(listOf("Words and speed", "Reset", "1", "word dictated", "After 10 seconds of dictation"), texts(card.view))

        speak(1_499, 599_500)
        card.refresh()
        assertEquals(listOf("Words and speed", "Reset", "1,500", "words dictated", "150", "words a minute"), texts(card.view))
    }

    @Test @Config(sdk = [35], qualifiers = "zh-rHK") fun cardSpeaksCantonese() {
        stats.addDictation("字".repeat(200), 60_000, notes)
        val shown = texts(SpeedCard(ui(), stats).view)
        assertTrue(shown.toString(), shown.containsAll(listOf("200", "語音輸入字數", "每分鐘講幾多個字")))
    }

    @Test fun largeTextPutsTheNumbersBelowEachOther() {
        speak(150, 60_000)
        fun numbers(fontScale: Float): LinearLayout {
            val configuration = Configuration(app.resources.configuration)
            configuration.fontScale = fontScale
            configuration.screenWidthDp = 360
            val card = SpeedCard(ContextThemeWrapper(app.createConfigurationContext(configuration), R.style.Theme_Munia), stats)
            return descendants(card.view).filterIsInstance<LinearLayout>().first { it.isScreenReaderFocusable }.parent as LinearLayout
        }
        assertEquals(LinearLayout.HORIZONTAL, numbers(fontScale = 1f).orientation)
        assertEquals(LinearLayout.VERTICAL, numbers(fontScale = 2f).orientation)
    }

    @Test fun talkBackReadsEachNumberWithItsLabel() {
        speak(150, 60_000)
        val card = SpeedCard(ui(), stats)
        val group = descendants(card.view).filterIsInstance<LinearLayout>().first { it.isScreenReaderFocusable }
        assertEquals(listOf("150", "words dictated"), texts(group))
        assertTrue(descendants(card.view).filterIsInstance<TextView>().first().isAccessibilityHeading)
        descendants(card.view).filterIsInstance<Button>().forEach { assertTrue(it.minHeight >= app.dp(MIN_TOUCH_DP)) }
    }

    @Test fun resetAsksFirst() {
        speak(150, 60_000)
        val card = SpeedCard(ui(), stats)
        tap(card.view, "Reset")
        (ShadowAlertDialog.getLatestAlertDialog() as AlertDialog).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertEquals(150, stats.totals.words)

        tap(card.view, "Reset")
        (ShadowAlertDialog.getLatestAlertDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertTrue(stats.totals.isEmpty)
        assertTrue(EMPTY in texts(card.view))
    }

    // Home

    @Test fun aBuildWithoutVoiceInputShowsNoCard() {
        home().use { controller ->
            val shown = texts(controller.get().window.decorView)
            assertEquals(BuildConfig.CLOUD_INTEGRATION, "Words and speed" in shown)
        }
    }

    @Test fun homeFollowsTheBubble() {
        assumeTrue(BuildConfig.CLOUD_INTEGRATION)
        home().use { controller ->
            val decor = controller.get().window.decorView
            assertTrue("Words and speed" in texts(decor))
            assertTrue(EMPTY in texts(decor))
            speak(25, 10_000)
            idle()
            assertTrue("25" in texts(decor))
            assertTrue("150" in texts(decor))

            controller.pause().stop()
            speak(25, 10_000)
            idle()
            // The card does not listen in the background. It catches up when Home comes back.
            assertTrue("25" in texts(decor))
            controller.start().resume()
            assertTrue("50" in texts(decor))
        }
    }

    private companion object {
        const val EMPTY = "Words you dictate into other apps are counted here. Practice in Munia is not."
    }
}
