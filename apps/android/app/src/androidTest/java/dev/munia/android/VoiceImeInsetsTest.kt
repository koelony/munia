package dev.munia.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class VoiceImeInsetsTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val screen by lazy { runner.uiAutomation }

    private val context get() = runner.targetContext
    private val component get() = "${context.packageName}/.MuniaKeyboard"
    private var previousIme: String? = null
    private var previouslyEnabled = false

    @Before fun selectIme() {
        val resolver = context.contentResolver
        previousIme = Settings.Secure.getString(resolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        previouslyEnabled = context.getSystemService(InputMethodManager::class.java)
            .enabledInputMethodList.any { it.id == component }
        shell("ime enable $component")
        shell("ime set $component")
        assertEquals(component, Settings.Secure.getString(resolver, Settings.Secure.DEFAULT_INPUT_METHOD))
    }

    @After fun restoreIme() {
        previousIme?.takeIf { it != component && it.matches(Regex("[a-zA-Z0-9_./]+")) }
            ?.let { shell("ime set $it") }
        if (!previouslyEnabled) shell("ime disable $component")
    }

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(screen.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    @Test fun dictateClearsNavigationOnFirstVisibleFrameAndAfterEditorRestart() {
        screen.serviceInfo = screen.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        val host = runner.startActivitySync(
            Intent(context, VoiceImeTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as VoiceImeTestActivity
        try {
            screen.waitForIdle(100, 3000)
            tapEditor(host)
            runner.runOnMainSync { host.window.insetsController?.show(WindowInsets.Type.ime()) }
            tapVoice()
            val first = waitForBounds("Dictate")
            val metrics = host.windowManager.currentWindowMetrics
            val nav = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout(),
            )
            val gestures = metrics.windowInsets.getInsets(WindowInsets.Type.mandatorySystemGestures())
            val inset = maxOf(nav.bottom, gestures.bottom)
            assertTrue("The test needs a bottom navigation area", inset > 0)
            val safeBottom = metrics.bounds.bottom - inset
            assertTrue("First visible Dictate button ${first.bottom} extends past navigation top $safeBottom",
                first.bottom <= safeBottom)
            assertTrue("The entire Dictate button should be visible", first.height() >= host.dp(48))

            // Android animates the IME window from the taller typing layout to Voice.
            // Compare settled positions, and check safety separately on each first visible frame.
            screen.waitForIdle(500, 3000)
            val settled = waitForBounds("Dictate").bottom
            assertTrue("Settled Dictate extends into navigation", settled <= safeBottom)

            setEditorType(host, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
            waitForBounds(context.getString(R.string.keyboard_password))
            setEditorType(host, InputType.TYPE_CLASS_TEXT)
            tapVoice()
            val reopened = waitForBounds("Dictate")
            assertTrue("Reopened Dictate extends into navigation", reopened.bottom <= safeBottom)
            assertTrue("Reopened Dictate should be fully visible", reopened.height() >= host.dp(48))
            screen.waitForIdle(500, 3000)
            assertEquals(settled, waitForBounds("Dictate").bottom)
        } finally {
            runner.runOnMainSync { host.finish() }
        }
    }

    private fun tapVoice() {
        // The editor restart can still be animating the IME window. Act on the button itself.
        assertTrue(waitForControl("Voice").performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun tapEditor(host: VoiceImeTestActivity) {
        val location = IntArray(2)
        runner.runOnMainSync {
            host.editor.getLocationOnScreen(location)
            location[0] += host.editor.width / 2
            location[1] += host.editor.height / 2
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

    private fun setEditorType(host: VoiceImeTestActivity, type: Int) {
        runner.runOnMainSync {
            host.editor.inputType = type
            host.getSystemService(InputMethodManager::class.java).restartInput(host.editor)
        }
    }

    private fun waitForBounds(label: String): Rect =
        Rect().also(waitForControl(label)::getBoundsInScreen)

    private fun waitForControl(label: String): AccessibilityNodeInfo {
        val deadline = SystemClock.uptimeMillis() + 5_000
        do {
            for (window in screen.windows) {
                if (window.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
                window.root?.let { findControl(it, label) }?.let { return it }
            }
            SystemClock.sleep(16)
        } while (SystemClock.uptimeMillis() < deadline)
        error("No visible IME control named $label")
    }

    private fun findControl(node: AccessibilityNodeInfo, label: String): AccessibilityNodeInfo? {
        if (node.isVisibleToUser && node.text?.toString() == label) {
            return node
        }
        for (index in 0 until node.childCount) {
            node.getChild(index)?.let { findControl(it, label) }?.let { return it }
        }
        return null
    }
}
