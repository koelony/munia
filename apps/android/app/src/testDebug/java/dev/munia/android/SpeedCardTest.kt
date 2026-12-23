package dev.munia.android

import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.time.Duration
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
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeedCardTest {
    private val app = RuntimeEnvironment.getApplication()
    private val stats = SpeedStats(app)
    private val notes = "com.example.notes"
    private var now = 1_000L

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
        // A new instance reads what the keyboard or the bubble stored, as after a restart.
        assertEquals(SpeedTotals(words = 6, cjkWords = 2, speakingMs = 6_500), SpeedStats(app).totals)
        val stored = app.getSharedPreferences("speed_stats", Context.MODE_PRIVATE).all
        assertEquals(setOf("words", "cjk-words", "speaking-ms"), stored.keys)
        assertTrue(stored.values.all { it is Number })
    }

    @Test fun practiceEmptyTextAndMissingTimeDoNotCount() {
        stats.addDictation("Practice in Munia's own field", 4_000, app.packageName)
        stats.addDictation("", 4_000, notes)
        stats.addDictation(" … ", 4_000, notes)
        stats.addDictation("No recording", 0, notes)
        assertEquals(SpeedTotals(), stats.totals)
    }

    @Test fun aNewTypingTestReplacesTheLastOneAndResetClearsEverything() {
        speak(30, 12_000)
        stats.saveTyping(TypingResult(20f, 30_000, cjk = true))
        stats.saveTyping(TypingResult(22f, 24_000, cjk = false))
        assertEquals(TypingResult(22f, 24_000, cjk = false), SpeedStats(app).totals.typing)
        assertEquals(30, stats.totals.words)
        stats.reset()
        assertEquals(SpeedTotals(), SpeedStats(app).totals)
        assertTrue(app.getSharedPreferences("speed_stats", Context.MODE_PRIVATE).all.isEmpty())
    }

    // Card

    @Test fun emptyCardSaysWhatIsMissingAndOffersNoReset() {
        val shown = texts(SpeedCard(ui(), stats) {}.view)
        assertTrue("Nothing dictated yet" in shown)
        assertTrue("After 10 seconds of dictation" in shown)
        assertTrue("Not measured yet" in shown)
        assertTrue("Measure typing speed" in shown)
        assertFalse("Reset" in shown)
        assertFalse(shown.any { "faster" in it || "a minute" in it })
    }

    @Test fun cardShowsEachNumberOnlyOnceItIsKnown() {
        val card = SpeedCard(ui(), stats) {}
        speak(1, 500)
        card.refresh()
        assertTrue("1 word dictated" in texts(card.view))
        assertTrue("After 10 seconds of dictation" in texts(card.view))

        speak(1_499, 599_500)
        card.refresh()
        assertTrue("1,500 words dictated" in texts(card.view))
        assertTrue("150 words a minute" in texts(card.view))
        assertTrue("Not measured yet" in texts(card.view))
        assertFalse(texts(card.view).any { "faster" in it })

        stats.saveTyping(TypingResult(20f, 30_000, cjk = false))
        card.refresh()
        assertTrue("40 words a minute" in texts(card.view))
        assertTrue("3.8× faster than typing" in texts(card.view))
        assertTrue("Measure typing speed again" in texts(card.view))
    }

    @Test fun cardDoesNotCompareDifferentLanguagesOrClaimSlowSpeechIsFaster() {
        val differ = "Not compared, because your dictated text and your typing test are in different languages."
        speak(150, 60_000)
        stats.saveTyping(TypingResult(33f, 60_000, cjk = true))
        val shown = texts(SpeedCard(ui(), stats) {}.view)
        assertTrue(differ in shown)
        assertFalse(shown.any { "faster" in it })

        stats.saveTyping(TypingResult(160f, 60_000, cjk = false))
        val slower = texts(SpeedCard(ui(), stats) {}.view)
        assertTrue("160 words a minute" in slower)
        assertFalse(differ in slower)
        assertFalse(slower.any { "faster" in it })
    }

    @Test @Config(sdk = [35], qualifiers = "zh-rHK") fun cardSpeaksCantonese() {
        stats.addDictation("字".repeat(200), 60_000, notes)
        stats.saveTyping(TypingResult(40f, 60_000, cjk = true))
        val shown = texts(SpeedCard(ui(), stats) {}.view)
        assertTrue(shown.toString(), "語音輸入咗 200 個字" in shown)
        assertTrue("每分鐘 200 字" in shown)
        assertTrue("講嘢速度係打字嘅 5.0 倍" in shown)
    }

    @Test fun talkBackReadsEachNumberWithItsLabel() {
        speak(150, 60_000)
        val card = SpeedCard(ui(), stats) {}
        val group = descendants(card.view).filterIsInstance<LinearLayout>().first { it.isScreenReaderFocusable }
        assertEquals(listOf("Speaking", "150 words a minute"), texts(group))
        assertTrue(descendants(card.view).filterIsInstance<TextView>().first().isAccessibilityHeading)
        descendants(card.view).filterIsInstance<Button>().forEach { assertTrue(it.minHeight >= app.dp(MIN_TOUCH_DP)) }
    }

    @Test fun resetAsksFirst() {
        speak(150, 60_000)
        val card = SpeedCard(ui(), stats) {}
        tap(card.view, "Reset")
        (ShadowAlertDialog.getLatestAlertDialog() as AlertDialog).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertEquals(150, stats.totals.words)

        tap(card.view, "Reset")
        (ShadowAlertDialog.getLatestAlertDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertTrue(stats.totals.isEmpty)
        assertTrue("Nothing dictated yet" in texts(card.view))
    }

    // Home

    @Test fun aBuildWithoutVoiceInputShowsNoCard() {
        home().use { controller ->
            val shown = texts(controller.get().window.decorView)
            assertEquals(BuildConfig.CLOUD_INTEGRATION, "Words and speed" in shown)
        }
    }

    @Test fun homeFollowsTheKeyboardAndTheBubble() {
        assumeTrue(BuildConfig.CLOUD_INTEGRATION)
        home().use { controller ->
            val decor = controller.get().window.decorView
            assertTrue("Words and speed" in texts(decor))
            assertTrue("Nothing dictated yet" in texts(decor))
            speak(25, 10_000)
            idle()
            assertTrue("25 words dictated" in texts(decor))
            assertTrue("150 words a minute" in texts(decor))

            controller.pause().stop()
            speak(25, 10_000)
            idle()
            // The card does not listen in the background. It catches up when Home comes back.
            assertTrue("25 words dictated" in texts(decor))
            controller.start().resume()
            assertTrue("50 words dictated" in texts(decor))
        }
    }

    @Test fun homeOpensTheTypingTest() {
        assumeTrue(BuildConfig.CLOUD_INTEGRATION)
        home().use { controller ->
            val decor = controller.get().window.decorView
            tap(decor, "Measure typing speed")
            assertTrue(TypingSentence.ENGLISH.text in texts(decor))
            assertFalse("Words and speed" in texts(decor))
            val state = Bundle().also(controller::saveInstanceState)
            assertEquals("TYPING_TEST", state.getString("screen"))
        }
        activity("TYPING_TEST").use { assertTrue(TypingSentence.ENGLISH.text in texts(it.get().window.decorView)) }
    }

    // Typing test

    private class Shown(val page: LinearLayout, val test: TypingTestPage, var home: Int = 0, var picker: Int = 0)

    private fun typingTest(muniaSelected: Boolean = false): Shown {
        lateinit var shown: Shown
        val page = LinearLayout(ui()).apply { orientation = LinearLayout.VERTICAL }
        shown = Shown(page, TypingTestPage(
            page, stats, { muniaSelected }, { shown.picker++ }, {}, { shown.home++ }, now = { now },
        ))
        return shown
    }

    private fun field(page: View) = descendants(page).filterIsInstance<EditText>().single()

    private fun type(page: View, text: String, keyMs: Long = 300) = text.forEach {
        now += keyMs
        field(page).append(it.toString())
    }

    @Test fun typingTheSentenceStoresOnlyTheSpeed() {
        val shown = typingTest()
        type(shown.page, TypingSentence.ENGLISH.text)
        tap(shown.page, "Done")
        val typing = checkNotNull(stats.totals.typing)
        assertEquals((TypingSentence.ENGLISH.text.length - 1) * 300L, typing.milliseconds)
        assertEquals(40.0, typing.wordsPerMinute!!, 1.0)
        assertTrue(texts(shown.page).any { it.endsWith("words a minute") })
        assertTrue(descendants(shown.page).none { it is EditText })
        tap(shown.page, "Back to Home")
        assertEquals(1, shown.home)
        val stored = app.getSharedPreferences("speed_stats", Context.MODE_PRIVATE).all
        assertTrue(stored.values.none { it is String })
        // Typing here is not dictation.
        assertEquals(0, stats.totals.words)
    }

    @Test fun keyboardsMayCorrectAndSuggestAsInAChat() {
        val type = field(typingTest().page).inputType
        assertTrue(type and InputType.TYPE_TEXT_FLAG_AUTO_CORRECT != 0)
        assertEquals(0, type and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
    }

    @Test fun theKeyboardsDoneKeyEndsTheTest() {
        val shown = typingTest()
        type(shown.page, TypingSentence.ENGLISH.text)
        field(shown.page).onEditorAction(EditorInfo.IME_ACTION_DONE)
        assertNotNull(stats.totals.typing)
        assertTrue(descendants(shown.page).none { it is EditText })
    }

    @Test fun unfinishedOrPastedTextSaysSoAndStoresNothing() {
        val shown = typingTest()
        tap(shown.page, "Done")
        assertTrue("This is not the sentence yet. Check for missing or wrong words." in texts(shown.page))
        now += 2_000
        field(shown.page).append(TypingSentence.ENGLISH.text)
        tap(shown.page, "Done")
        assertTrue(texts(shown.page).any { it.startsWith("Not enough of this was typed by hand") })
        assertNull(stats.totals.typing)

        // Starting again forgets the pasted text.
        tap(shown.page, "Start again")
        assertEquals("", field(shown.page).text.toString())
        type(shown.page, TypingSentence.ENGLISH.text)
        tap(shown.page, "Done")
        assertFalse(stats.totals.typing == null)
    }

    @Test fun aSpeedThatNobodyTypesSaysSoAndStoresNothing() {
        val shown = typingTest()
        type(shown.page, TypingSentence.ENGLISH.text, keyMs = 90)
        tap(shown.page, "Done")
        assertTrue(texts(shown.page).any { it.startsWith("This is faster than people type on a touch screen") })
        assertNull(stats.totals.typing)
    }

    @Test fun aChineseDictationStartsWithTheChineseSentence() {
        stats.addDictation("字".repeat(20), 8_000, notes)
        val shown = typingTest()
        assertTrue(TypingSentence.TRADITIONAL_CHINESE.text in texts(shown.page))
        tap(shown.page, "简体中文")
        assertTrue(TypingSentence.SIMPLIFIED_CHINESE.text in texts(shown.page))
        type(shown.page, TypingSentence.SIMPLIFIED_CHINESE.text, keyMs = 1_000)
        tap(shown.page, "Done")
        assertEquals(true, stats.totals.typing?.cjk)
    }

    @Test fun aSlowPersonMayTypeChineseAPhraseAtATime() {
        // The keyboard keeps each phrase to itself until it is chosen, here at 20 characters a minute.
        val shown = typingTest()
        tap(shown.page, "繁體中文")
        TypingSentence.TRADITIONAL_CHINESE.text.chunked(7).forEach {
            now += it.length * 3_000L
            field(shown.page).append(it)
        }
        tap(shown.page, "Done")
        // 33 of the 37 characters are words, the rest is punctuation.
        assertEquals(20.0 * 33 / 37, stats.totals.typing?.wordsPerMinute ?: 0.0, 0.01)
    }

    @Test fun theTimeStopsWhileThePersonChoosesAKeyboard() {
        assumeTrue(BuildConfig.CLOUD_INTEGRATION)
        activity("TYPING_TEST").use { controller ->
            val decor = controller.get().window.decorView
            val text = TypingSentence.ENGLISH.text
            fun type(part: String) = part.forEach {
                ShadowSystemClock.advanceBy(Duration.ofMillis(300))
                field(decor).append(it.toString())
            }
            type(text.take(50))
            controller.windowFocusChanged(false)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
            controller.windowFocusChanged(true)
            type(text.drop(50))
            tap(decor, "Done")
            // Nothing says when the first character began, nor the first one after the choice.
            assertEquals((text.length - 2) * 300L, stats.totals.typing?.milliseconds)
        }
    }

    @Test fun largeTextPutsTheLanguagesBelowEachOther() {
        fun choices(fontScale: Float): LinearLayout {
            val configuration = Configuration(app.resources.configuration)
            configuration.fontScale = fontScale
            configuration.screenWidthDp = 360
            val page = ContextThemeWrapper(app.createConfigurationContext(configuration), R.style.Theme_Munia).column()
            TypingTestPage(page, stats, { false }, {}, {}, {})
            return descendants(page).filterIsInstance<Button>().first { it.text.toString() == "English" }.parent as LinearLayout
        }
        assertEquals(LinearLayout.HORIZONTAL, choices(fontScale = 1f).orientation)
        assertEquals(LinearLayout.VERTICAL, choices(fontScale = 2f).orientation)
    }

    @Test fun screenReadersCanReadWhatWasTyped() {
        val entry = field(typingTest().page)
        // A description on a field can hide its text from them. The hint names the field.
        assertNull(entry.contentDescription)
        assertEquals("Type the sentence here", entry.hint.toString())
    }

    @Test fun theNoticeGoesAwayWhenAnotherKeyboardIsSelected() {
        assumeTrue(BuildConfig.CLOUD_INTEGRATION)
        fun select(keyboard: String) {
            val setting = Settings.Secure.DEFAULT_INPUT_METHOD
            Settings.Secure.putString(app.contentResolver, setting, keyboard)
            app.contentResolver.notifyChange(Settings.Secure.getUriFor(setting), null)
            idle()
        }
        select(ComponentName(app, MuniaKeyboard::class.java).flattenToShortString())
        activity("TYPING_TEST").use { controller ->
            val decor = controller.get().window.decorView
            assertTrue("Switch keyboard" in texts(decor))
            select("com.example.keyboard/.Keyboard")
            assertFalse("Switch keyboard" in texts(decor))
        }
    }

    @Test fun muniaKeyboardIsVoiceOnlySoAnotherOneIsAskedFor() {
        assertFalse("Switch keyboard" in texts(typingTest().page))
        val shown = typingTest(muniaSelected = true)
        assertTrue("Munia Keyboard is for voice only. Switch to the keyboard you type with." in texts(shown.page))
        tap(shown.page, "Switch keyboard")
        assertEquals(1, shown.picker)
    }
}
