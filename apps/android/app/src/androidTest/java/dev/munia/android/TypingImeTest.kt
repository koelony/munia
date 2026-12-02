package dev.munia.android

import android.content.Intent
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.text.InputFilter
import android.view.InputDevice
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import android.accessibilityservice.AccessibilityServiceInfo
import android.widget.EditText
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

class TypingImeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val screen by lazy { instrumentation.uiAutomation }
    private lateinit var activity: ImeTestActivity
    private lateinit var preferences: TypingPreferences
    private lateinit var settings: TypingSettings
    private var lastMode: String? = null
    private var lastChinese: String? = null
    private var previousEmoji: String? = null
    private var previousLearning: String? = null
    private var previousGestureTipViews = -1

    @Before fun startEditor() {
        assertEquals("Select Munia on the dedicated AVD before running connected tests",
            "${context.packageName}/.MuniaKeyboard",
            Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD))
        preferences = TypingPreferences(context)
        settings = preferences.read()
        lastMode = preferences.store.getString("last_manual_mode", null)
        lastChinese = preferences.store.getString("last_chinese_layout", null)
        previousEmoji = preferences.store.getString(TypingSettingsBridge.EMOJI_RECENTS, null)
        previousLearning = preferences.store.getString("candidate_counts_v1", null)
        previousGestureTipViews = preferences.store.getInt(TypingSettingsBridge.GESTURE_TIP_VIEWS, -1)
        preferences.update { TypingSettings(toneHints = false, vibration = false) }
        preferences.store.edit().putString("last_manual_mode", "ENGLISH")
            .putString("last_chinese_layout", "JYUTPING").remove(TypingSettingsBridge.EMOJI_RECENTS)
            .remove("candidate_counts_v1").putInt(TypingSettingsBridge.GESTURE_TIP_VIEWS, 0).apply()

        screen.serviceInfo = screen.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        activity = instrumentation.startActivitySync(
            Intent(context, ImeTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as ImeTestActivity
        instrumentation.waitForIdleSync()
        screen.waitForIdle(100, 3000)
        tapField(activity.textField)
        instrumentation.runOnMainSync { activity.window.insetsController?.show(WindowInsets.Type.ime()) }
        waitForNode("English ▾")
    }

    @After fun finishEditor() {
        if (::activity.isInitialized) {
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
        }
        if (::preferences.isInitialized) {
            preferences.update { settings }
            preferences.store.edit().putString("last_manual_mode", lastMode)
                .putString("last_chinese_layout", lastChinese)
                .putString(TypingSettingsBridge.EMOJI_RECENTS, previousEmoji)
                .putString("candidate_counts_v1", previousLearning)
                .apply {
                    if (previousGestureTipViews < 0) remove(TypingSettingsBridge.GESTURE_TIP_VIEWS)
                    else putInt(TypingSettingsBridge.GESTURE_TIP_VIEWS, previousGestureTipViews)
                }.apply()
        }
    }

    @Test fun englishTypingWritesToEditor() {
        type("hello")
        assertField(activity.textField, "hello")
    }

    @Test fun flickingDownOnWTypesItsDigit() {
        val key = waitForNode("w")
        assertEquals("w, swipe down for 2", key.contentDescription.toString())
        flickDown("w")
        assertField(activity.textField, "2")
    }

    @Test fun jyutpingFlickCommitsTheCandidateThenFullWidthPunctuation() {
        chooseLayout("粵拼")
        type("ngodei")
        flickDown("l")
        assertField(activity.textField, "我哋。")
    }

    @Test fun stationaryHoldPicksTheSecondaryOnRelease() {
        holdLabel("w")
        assertField(activity.textField, "2")
    }

    @Test fun theSwipeTipSkipsPrivateFieldsAndHidesWhenIncognitoStarts() {
        waitForNode("Dismiss swipe tip")
        tapLabel("English ▾")
        tapLabel("Incognito typing")
        try {
            screen.waitForIdle(100, 3000)
            assertNull(findNode("Dismiss swipe tip"))
        } finally {
            tapLabel("English ▾")
            tapLabel("Incognito typing")
        }
        waitForNode("Dismiss swipe tip")
        tapField(activity.noLearningField)
        screen.waitForIdle(100, 3000)
        tapLabel("a")
        assertField(activity.noLearningField, "a")
        assertNull(findNode("Dismiss swipe tip"))
    }

    @Test fun jyutpingNgodeiCommitsTraditionalChinese() {
        chooseLayout("粵拼")
        type("ngodei")
        tapLabel("我哋")
        assertField(activity.textField, "我哋")
    }

    @Test fun jyutpingUsesExtractedTextWhenSurroundingOffsetIsUnknown() {
        instrumentation.runOnMainSync {
            activity.extractedTextOnly = true
            activity.textField.setText("x ")
            activity.textField.setSelection(2)
        }
        chooseLayout("粵拼")
        type("ngodei")
        tapLabel("我哋")
        assertField(activity.textField, "x 我哋")
    }

    @Test fun aTruncatedChineseCandidateDoesNotUpdateLearning() {
        preferences.update { it.copy(learning = true) }
        val original = preferences.store.getString("candidate_counts_v1", null)
        chooseLayout("粵拼")
        type("ngodei")
        limitEditorToOneCharacter()
        tapLabel("我哋")
        assertField(activity.textField, "我")
        assertEquals(original, preferences.store.getString("candidate_counts_v1", null))
    }

    @Test fun aRejectedFollowUpDoesNotUpdateLearning() {
        preferences.update { it.copy(learning = true) }
        chooseLayout("倉頡")
        for (key in listOf("口, R", "一, M", "一, M", "口, R")) tapLabel(key)
        tapLabel("唔")
        assertField(activity.textField, "唔")
        waitForNode("該")
        val afterFirstCommit = preferences.store.getString("candidate_counts_v1", null)
        assertNotNull(afterFirstCommit)
        limitEditorToOneCharacter()
        tapLabel("該")
        assertField(activity.textField, "唔")
        assertEquals(afterFirstCommit, preferences.store.getString("candidate_counts_v1", null))
    }

    @Test fun cangjieAbCommitsMing() {
        chooseLayout("倉頡")
        tapLabel("日, A")
        tapLabel("月, B")
        tapLabel("明")
        assertField(activity.textField, "明")
    }

    @Test fun aSameTextCandidateLearnsAndCanBeUndoneAfterTheEditorConfirmsIt() {
        preferences.update { it.copy(learning = true) }
        chooseLayout("倉頡")
        tapLabel("日, A")
        waitForNode("日")
        tapLabel("日")
        assertField(activity.textField, "日")
        var learning = preferences.store.getString("candidate_counts_v1", null)
        repeat(50) {
            if (learning == null) {
                SystemClock.sleep(30)
                learning = preferences.store.getString("candidate_counts_v1", null)
            }
        }
        assertNotNull(learning)
        tapLabel("Delete")
        waitForNode("日")
        assertField(activity.textField, "日")
    }

    @Test fun movingFromVoiceToPasswordRestoresManualKeys() {
        tapLabel("Voice")
        waitForNode("Dictate")
        tapField(activity.passwordField)
        waitForNode(context.getString(R.string.keyboard_password))
        waitForNode("Delete")
        assertTrue("Voice and Chinese controls must be absent", listOf("Voice", "Dictate", "粵拼").none {
            findNode(it) != null
        })
        type("abc")
        assertField(activity.passwordField, "abc")
        tapLabel("Numbers and symbols")
        waitForNode("More symbols")
        assertTrue("Emoji should stay unavailable in passwords", findNode("Emoji") == null)
    }

    @Test fun backspaceSwipeDeletesPreviousWord() {
        type("say hello")
        assertField(activity.textField, "say hello")
        val bounds = boundsOf(waitForNode("Delete"))
        val start = SystemClock.uptimeMillis()
        val x = bounds.centerX()
        val y = bounds.centerY()
        val distance = 64 * context.resources.displayMetrics.density
        inject(start, MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat())
        for (step in 1..6) {
            SystemClock.sleep(16)
            inject(start, MotionEvent.ACTION_MOVE, x - distance * step / 6, y.toFloat())
        }
        inject(start, MotionEvent.ACTION_UP, x - distance, y.toFloat())
        assertField(activity.textField, "say ")
    }

    @Test fun emojiPageCommitsTextAndKeepsRecents() {
        tapLabel("Numbers and symbols")
        tapLabel("Emoji")
        tapLabel("😃")
        assertField(activity.textField, "😃")
        waitForNode("Recent 😃")
        tapLabel("Return to numbers and symbols")
        tapLabel("Emoji")
        waitForNode("Recent 😃")
        tapLabel("Food and drink")
        tapLabel("🍎")
        assertField(activity.textField, "😃🍎")
    }

    @Test fun anEmojiRejectedByTheEditorDoesNotBecomeRecent() {
        type("a")
        assertField(activity.textField, "a")
        limitEditorToOneCharacter()
        tapLabel("Numbers and symbols")
        tapLabel("Emoji")
        tapLabel("😃")
        assertField(activity.textField, "a")
        assertNull(preferences.store.getString(TypingSettingsBridge.EMOJI_RECENTS, null))
        assertNull(findNode("Recent 😃"))
    }

    @Test fun privateEditorDoesNotExposeOrRecordEmojiRecents() {
        holdLabel("Comma")
        tapLabel("😃")
        waitForNode("Recent 😃")
        tapField(activity.noLearningField)
        waitForNode("Comma")
        holdLabel("Comma")
        waitForNode("Faces")
        assertTrue(findNode("Recent 😃") == null)
        tapLabel("😉")
        assertField(activity.noLearningField, "😉")
        assertEquals("😃", preferences.store.getString(TypingSettingsBridge.EMOJI_RECENTS, null))
    }

    private fun limitEditorToOneCharacter() {
        instrumentation.runOnMainSync { activity.textField.filters = arrayOf(InputFilter.LengthFilter(1)) }
    }

    private fun chooseLayout(title: String) {
        tapLabel("English ▾")
        tapLabel(title)
        waitForNode("$title ▾")
    }

    private fun type(text: String) {
        for (letter in text) tapLabel(if (letter == ' ') "Space" else letter.toString())
    }

    private fun tapLabel(label: String) {
        val node = waitForNode(label)
        // Use the control's click action when available. Gesture tests still inject
        // actual touch events and wait for the keyboard window to settle.
        var target: AccessibilityNodeInfo? = node
        while (target != null && !target.isClickable) target = target.parent
        if (target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return
        screen.waitForIdle(100, 3000)
        val bounds = boundsOf(waitForNode(label))
        tap(bounds.centerX(), bounds.centerY())
    }

    private fun flickDown(label: String) {
        waitForNode(label)
        screen.waitForIdle(100, 3000)
        val bounds = boundsOf(waitForNode(label))
        val x = bounds.centerX().toFloat()
        val y = bounds.centerY().toFloat()
        val distance = 23 * context.resources.displayMetrics.density
        val start = SystemClock.uptimeMillis()
        inject(start, MotionEvent.ACTION_DOWN, x, y)
        for (step in 1..5) {
            SystemClock.sleep(12)
            inject(start, MotionEvent.ACTION_MOVE, x, y + distance * step / 5)
        }
        inject(start, MotionEvent.ACTION_UP, x, y + distance)
    }

    private fun holdLabel(label: String) {
        waitForNode(label)
        screen.waitForIdle(100, 3000)
        val bounds = boundsOf(waitForNode(label))
        val x = bounds.centerX().toFloat()
        val y = bounds.centerY().toFloat()
        val start = SystemClock.uptimeMillis()
        inject(start, MotionEvent.ACTION_DOWN, x, y)
        SystemClock.sleep(650)
        inject(start, MotionEvent.ACTION_UP, x, y)
    }

    private fun tapField(field: EditText) {
        val location = IntArray(2)
        instrumentation.runOnMainSync { field.getLocationOnScreen(location) }
        tap(location[0] + field.width / 2, location[1] + field.height / 2)
    }

    private fun tap(x: Int, y: Int) {
        val start = SystemClock.uptimeMillis()
        inject(start, MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat())
        inject(start, MotionEvent.ACTION_UP, x.toFloat(), y.toFloat())
    }

    private fun inject(start: Long, action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0)
        try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            assertTrue("Android rejected the touch event", screen.injectInputEvent(event, true))
        } finally {
            event.recycle()
        }
    }

    private fun assertField(field: EditText, expected: String) {
        var actual = ""
        for (attempt in 0 until 80) {
            instrumentation.runOnMainSync { actual = field.text.toString() }
            if (actual == expected) return
            SystemClock.sleep(50)
        }
        assertEquals(expected, actual)
    }

    private fun waitForNode(label: String): AccessibilityNodeInfo {
        repeat(100) {
            findNode(label)?.let { return it }
            SystemClock.sleep(50)
        }
        error("No visible keyboard control with label $label")
    }

    private fun findNode(label: String): AccessibilityNodeInfo? =
        screen.windows.asSequence().sortedByDescending { it.layer }.mapNotNull { it.root }
            .firstNotNullOfOrNull { findNode(it, label) }

    private fun findNode(node: AccessibilityNodeInfo, label: String): AccessibilityNodeInfo? {
        if (node.packageName?.toString() == context.packageName && node.isVisibleToUser &&
            (node.text?.toString() == label || node.contentDescription?.toString() == label ||
                node.contentDescription?.toString()?.startsWith("$label, swipe down for ") == true)
        ) {
            if (!boundsOf(node).isEmpty) return node
        }
        for (index in 0 until node.childCount) {
            node.getChild(index)?.let { findNode(it, label) }?.let { return it }
        }
        return null
    }

    private fun boundsOf(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)

    companion object {
        private val runner get() = InstrumentationRegistry.getInstrumentation()
        private val secure get() = runner.targetContext.contentResolver
        private val component get() = "${runner.targetContext.packageName}/.MuniaKeyboard"
        private var previousIme: String? = null
        private var previouslyEnabled = false

        @JvmStatic @BeforeClass fun selectIme() {
            previousIme = Settings.Secure.getString(secure, Settings.Secure.DEFAULT_INPUT_METHOD)
            previouslyEnabled = runner.targetContext.getSystemService(InputMethodManager::class.java)
                .enabledInputMethodList.any { it.id == component }
            // The debug APK may have just been replaced by connectedDebugAndroidTest.
            shell("ime enable $component")
            shell("ime set $component")
            repeat(50) {
                if (Settings.Secure.getString(secure, Settings.Secure.DEFAULT_INPUT_METHOD) == component) return
                SystemClock.sleep(100)
            }
            error("Android did not select the Munia IME")
        }

        @JvmStatic @AfterClass fun restoreIme() {
            previousIme?.takeIf { it != component && it.matches(Regex("[a-zA-Z0-9_./]+")) }?.let { shell("ime set $it") }
            if (!previouslyEnabled) shell("ime disable $component")
        }

        private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
            runner.uiAutomation.executeShellCommand(command),
        ).bufferedReader().use { it.readText() }
    }

}
