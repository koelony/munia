package dev.munia.android

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.text.Selection
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import java.time.Duration
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** A bubble over another app's text field, with a finger and a microphone. */
@RunWith(RobolectricTestRunner::class)
abstract class HoldFixture {
    protected val context = RuntimeEnvironment.getApplication()
    private val controller = Robolectric.buildService(MuniaFloatingService::class.java)
    protected val service: MuniaFloatingService get() = controller.get()
    internal val microphone = FakeMicrophone()
    protected val field = Field()
    private var downAt = 0L

    /** Chooses who transcribes. Runs before the bubble starts. */
    protected abstract fun chooseHost()

    @Before fun startBubble() {
        ShadowChoreographer.setPaused(true)
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        ShadowAudioRecord.setSourceProvider { microphone }
        chooseHost()
        VoicePreferences(context).apply {
            floatingBubbleEnabled = true
            polishHold = true // Off by default. Most tests follow a hold to its last step.
        }
        FakeBubbleConnection.field = field
        controller.create()
    }

    @After fun stopBubble() = controller.destroy().let { }

    internal val totals get() = SpeedStats(context).totals
    internal val state get() = ReflectionHelpers.getField<FloatingBubbleStateMachine>(service, "stateMachine").state
    internal val tracker get() = ReflectionHelpers.getField<BubbleTouchTracker>(service, "touchTracker")
    internal val result get() = ReflectionHelpers.getField<BubbleResult>(service, "result")
    internal fun dock() = ReflectionHelpers.getField<BubblePosition?>(service, "dockPosition")
    protected val busy get() = state == FloatingBubbleState.RECORDING || state == FloatingBubbleState.PROCESSING
    protected val idle get() = state == FloatingBubbleState.IDLE
    protected fun label(name: String) = ReflectionHelpers.getField<TextView>(service, name)

    /** Another app with an open keyboard. The bubble has Android's connection to its field. */
    protected fun openChat() {
        val chat = window(1, AccessibilityWindowInfo.TYPE_APPLICATION)
        shadowOf(service).setWindows(listOf(chat, window(2, AccessibilityWindowInfo.TYPE_INPUT_METHOD)))
        shadowOf(service).setRootInActiveWindow(AccessibilityNodeInfo().apply {
            packageName = CHAT_APP
            shadowOf(this).setAccessibilityWindowInfo(chat)
            ReflectionHelpers.callInstanceMethod<Unit>(this, "setSealed", ClassParameter.from(Boolean::class.javaPrimitiveType, true))
        })
        ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
        ReflectionHelpers.setField(AccessibilityService::class.java, service, "mInputMethod", service.onCreateInputMethod())
        shadowOf(service).startInput(EditorInfo().apply {
            packageName = CHAT_APP
            inputType = InputType.TYPE_CLASS_TEXT
        })
        settle()
    }

    private fun window(id: Int, type: Int) = AccessibilityWindowInfo().also {
        shadowOf(it).setId(id)
        shadowOf(it).setType(type)
        shadowOf(it).setActive(type == AccessibilityWindowInfo.TYPE_APPLICATION)
    }

    /** Puts a finger on the bubble and keeps it there until the microphone is open. */
    protected fun press(waitForMicrophone: Boolean = true) {
        microphone.speak(0)
        touch(MotionEvent.ACTION_DOWN)
        advance(320)
        if (!waitForMicrophone) return
        startForeground()
        waitUntil("the recording") { label("detailLabel").text.toString() == context.getString(R.string.hold_to_talk_hint) }
    }

    protected fun startForeground() {
        waitUntil("the microphone service") { shadowOf(context).peekNextStartedService() != null }
        Robolectric.buildService(FloatingMicForegroundService::class.java, shadowOf(context).nextStartedService)
            .create().startCommand(0, 1)
    }

    protected fun speakUntilText(there: () -> Boolean = { field.text.contains("word1") }) {
        microphone.speak(1)
        waitUntil("quick text", there)
    }

    protected fun move(dx: Float, dy: Float, heldMs: Long? = null) = touch(MotionEvent.ACTION_MOVE, dx, dy, heldMs = heldMs)
    protected fun release(dx: Float = 0f, dy: Float = 0f) = touch(MotionEvent.ACTION_UP, dx, dy)

    /** [heldMs] is how long the finger has been down, whatever the clock says. */
    protected fun touch(action: Int, dx: Float = 0f, dy: Float = 0f, pointers: Int = 1, heldMs: Long? = null) {
        if (action == MotionEvent.ACTION_DOWN) downAt = SystemClock.uptimeMillis()
        val now = if (heldMs == null) SystemClock.uptimeMillis() else downAt + heldMs
        val properties = Array(pointers) { MotionEvent.PointerProperties().apply { id = it } }
        val places = Array(pointers) { MotionEvent.PointerCoords().apply { x = 300f + dx + 20 * it; y = 300f + dy } }
        val event = MotionEvent.obtain(downAt, now, action, pointers, properties, places, 0, 0, 1f, 1f, 0, 0, 0, 0)
        ReflectionHelpers.getField<View>(service, "compactBubble").dispatchTouchEvent(event)
        event.recycle()
    }

    protected fun advance(milliseconds: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(milliseconds))

    /** Runs Android's clock at the real speed. */
    protected fun settle() {
        Thread.sleep(5)
        advance(5)
    }

    protected fun waitUntil(what: String, done: () -> Boolean) {
        val limit = System.nanoTime() + Duration.ofSeconds(5).toNanos()
        while (!done()) {
            check(System.nanoTime() < limit) { "No sign of $what; state=$state field=${field.text}" }
            settle()
        }
    }

    protected inner class Field : BaseInputConnection(View(context), true) {
        @Volatile var answers = true
        val text get() = editable.toString()
        val styles get() = checkNotNull(editable).let { it.getSpans(0, it.length, android.text.style.CharacterStyle::class.java).size }

        fun start(words: String) {
            checkNotNull(editable).append(words)
            Selection.setSelection(editable, words.length)
        }

        fun clear() = checkNotNull(editable).clear()

        override fun getSurroundingText(before: Int, after: Int, flags: Int) =
            if (answers) super.getSurroundingText(before, after, flags) else null
    }

    private companion object {
        const val CHAT_APP = "com.example.chat"
    }
}
