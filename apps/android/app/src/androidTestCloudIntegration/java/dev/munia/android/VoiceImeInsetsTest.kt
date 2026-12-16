package dev.munia.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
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
    private val component get() = ComponentName(context, MuniaKeyboard::class.java).flattenToShortString()
    private var previousIme: String? = null
    private var previouslyEnabled = false

    private val animationScales = mutableMapOf<String, String>()

    @Before fun selectIme() {
        val resolver = context.contentResolver
        previousIme = Settings.Secure.getString(resolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        previouslyEnabled = context.getSystemService(InputMethodManager::class.java)
            .enabledInputMethodList.any { it.id == component }
        // Accessibility reports the translated window bounds even before the IME slides on screen.
        // Disable only the system transition for this layout measurement.
        for (key in listOf("window_animation_scale", "transition_animation_scale", "animator_duration_scale")) {
            animationScales[key] = shell("settings get global $key").trim()
            shell("settings put global $key 0")
        }
        shell("ime enable $component")
        shell("ime set $component")
        assertEquals(component, Settings.Secure.getString(resolver, Settings.Secure.DEFAULT_INPUT_METHOD))
    }

    @After fun restoreIme() {
        previousIme?.takeIf { it != component && it.matches(Regex("[a-zA-Z0-9_./]+")) }
            ?.let { shell("ime set $it") }
        if (!previouslyEnabled) shell("ime disable $component")
        for ((key, value) in animationScales) {
            if (value.toFloatOrNull() != null) shell("settings put global $key $value")
            else shell("settings delete global $key")
        }
    }

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(screen.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    @Test fun dictateClearsNavigationOnFirstVisibleFrameAndAfterEditorRestart() {
        screen.serviceInfo = screen.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        val host = runner.startActivitySync(
            Intent(context, ImeTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as ImeTestActivity
        try {
            screen.waitForIdle(100, 3000)
            tapEditor(host)
            runner.runOnMainSync { host.window.insetsController?.show(WindowInsets.Type.ime()) }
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

            setEditorType(host, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
            waitForBounds("Voice input is unavailable in this field.")
            setEditorType(host, InputType.TYPE_CLASS_TEXT)
            waitForBounds("Dictate")
            // Android can animate the entire IME window when the editor changes input type.
            screen.waitForIdle(500, 3000)
            assertEquals(first.bottom, waitForBounds("Dictate").bottom)
        } finally {
            runner.runOnMainSync { host.finish() }
        }
    }

    private fun tapEditor(host: ImeTestActivity) {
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

    private fun setEditorType(host: ImeTestActivity, type: Int) {
        runner.runOnMainSync {
            host.editor.inputType = type
            host.getSystemService(InputMethodManager::class.java).restartInput(host.editor)
        }
    }

    private fun waitForBounds(label: String): Rect {
        val deadline = SystemClock.uptimeMillis() + 5_000
        do {
            for (window in screen.windows) {
                if (window.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
                window.root?.let { findBounds(it, label) }?.let { return it }
            }
            SystemClock.sleep(16)
        } while (SystemClock.uptimeMillis() < deadline)
        error("No visible IME control named $label")
    }

    private fun findBounds(node: AccessibilityNodeInfo, label: String): Rect? {
        if (node.isVisibleToUser && node.text?.toString() == label) {
            return Rect().also(node::getBoundsInScreen)
        }
        for (index in 0 until node.childCount) {
            node.getChild(index)?.let { findBounds(it, label) }?.let { return it }
        }
        return null
    }
}
