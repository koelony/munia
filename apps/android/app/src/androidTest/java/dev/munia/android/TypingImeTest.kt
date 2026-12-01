package dev.munia.android

import android.content.Intent
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import android.accessibilityservice.AccessibilityServiceInfo
import android.widget.EditText
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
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

    @Before fun startEditor() {
        assertEquals("Select Munia on the dedicated AVD before running connected tests",
            "${context.packageName}/.MuniaKeyboard",
            Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD))
        preferences = TypingPreferences(context)
        settings = preferences.read()
        lastMode = preferences.store.getString("last_manual_mode", null)
        lastChinese = preferences.store.getString("last_chinese_layout", null)
        preferences.save(TypingSettings(toneHints = false, vibration = false))
        preferences.store.edit().putString("last_manual_mode", "ENGLISH")
            .putString("last_chinese_layout", "JYUTPING").apply()

        screen.serviceInfo = screen.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        activity = instrumentation.startActivitySync(
            Intent(context, ImeTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as ImeTestActivity
        instrumentation.waitForIdleSync()
        tapField(activity.textField)
        waitForNode("English ▾")
    }

    @After fun finishEditor() {
        if (::activity.isInitialized) {
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
        }
        if (::preferences.isInitialized) {
            preferences.save(settings)
            preferences.store.edit().putString("last_manual_mode", lastMode)
                .putString("last_chinese_layout", lastChinese).apply()
        }
    }

    @Test fun englishTypingWritesToEditor() {
        type("hello")
        assertField(activity.textField, "hello")
    }

    @Test fun jyutpingNgodeiCommitsTraditionalChinese() {
        chooseLayout("粵拼")
        type("ngodei")
        tapLabel("我哋")
        assertField(activity.textField, "我哋")
    }

    @Test fun cangjieAbCommitsMing() {
        chooseLayout("倉頡")
        tapLabel("日, A")
        tapLabel("月, B")
        tapLabel("明")
        assertField(activity.textField, "明")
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
    }

    @Test fun backspaceSwipeDeletesPreviousWord() {
        type("say hello")
        assertField(activity.textField, "say hello")
        val bounds = waitForNode("Delete")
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

    private fun chooseLayout(title: String) {
        tapLabel("English ▾")
        tapLabel(title)
        waitForNode("$title ▾")
    }

    private fun type(text: String) {
        for (letter in text) tapLabel(if (letter == ' ') "Space" else letter.toString())
    }

    private fun tapLabel(label: String) {
        val bounds = waitForNode(label)
        tap(bounds.centerX(), bounds.centerY())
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

    private fun waitForNode(label: String): Rect {
        repeat(100) {
            findNode(label)?.let { return it }
            SystemClock.sleep(50)
        }
        error("No visible keyboard control with label $label")
    }

    private fun findNode(label: String): Rect? =
        screen.windows.asSequence().sortedByDescending { it.layer }.mapNotNull { it.root }
            .firstNotNullOfOrNull { findNode(it, label) }

    private fun findNode(node: AccessibilityNodeInfo, label: String): Rect? {
        if (node.packageName?.toString() == context.packageName && node.isVisibleToUser &&
            (node.text?.toString() == label || node.contentDescription?.toString() == label)
        ) {
            val bounds = Rect().also(node::getBoundsInScreen)
            if (!bounds.isEmpty) return bounds
        }
        for (index in 0 until node.childCount) {
            node.getChild(index)?.let { findNode(it, label) }?.let { return it }
        }
        return null
    }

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
