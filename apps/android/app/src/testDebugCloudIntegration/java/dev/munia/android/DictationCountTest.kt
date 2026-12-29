package dev.munia.android

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.os.Looper
import android.os.storage.StorageManager
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.TextAttribute
import android.widget.TextView
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAccessibilityService
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowStorageManager
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

private const val CHAT = "com.example.chat"

/** Whole takes, from the microphone to the text field. The microphone, the paired computer and the other app are fakes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [FakePairedComputer::class, FakeStorage::class, FakeAccessibility::class, FakeBubbleConnection::class])
class DictationCountTest {
    private val context = RuntimeEnvironment.getApplication()
    private val keyboard = Robolectric.buildService(MuniaKeyboard::class.java)
    private val bubble = Robolectric.buildService(MuniaFloatingService::class.java)
    private val microphone = FakeMicrophone()
    private val takeEnded = CountDownLatch(1)
    @Volatile private var firstPartArrived = true
    private val totals get() = SpeedStats(context).totals

    @Before fun setUp() {
        // Otherwise each frame of the bubble's animation moves Android's clock ahead by itself.
        ShadowChoreographer.setPaused(true)
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        ShadowAudioRecord.setSourceProvider { microphone }
        SpeechSetup(context).relay = fixturePairing
        VoicePreferences(context).floatingBubbleEnabled = true
        FakePairedComputer.transcribe = { "um hello there world" }
        FakePairedComputer.polish = { "Hello there, world." }
        keyboard.create()
        bubble.create()
    }

    @After fun tearDown() {
        takeEnded.countDown()
        bubble.destroy()
        keyboard.destroy()
    }

    @Test fun countsTheTextThatWentInAndTheLengthOfTheTake() {
        val field = Field()
        val view = keyboardTake(field, seconds = 12)
        waitUntil("the end of the take") { view.shows("Inserted · 0:12") }
        assertEquals("Hello there, world.", field.text)
        assertEquals(SpeedTotals(words = 3, speakingMs = 12_000), totals)
    }

    @Test fun textThatDidNotReachTheFieldIsNotCounted() {
        val view = keyboardTake(Field(keepsText = false), seconds = 12)
        waitUntil("the end of the take") { view.shows("Text wasn’t inserted · 0:12") }
        assertEquals(SpeedTotals(), totals)
    }

    @Test fun practiceInMuniasOwnFieldIsNotCounted() {
        val view = keyboardTake(Field(), seconds = 12, app = context.packageName)
        waitUntil("the end of the take") { view.shows("Inserted · 0:12") }
        assertEquals(SpeedTotals(), totals)
    }

    @Test fun aPartThatFailedAddsNoWordsAndNoTime() {
        failFirstPart()
        val view = keyboardTake(Field(), seconds = 30)
        waitUntil("the end of the take") { view.shows("Inserted with a gap · 0:30") }
        assertEquals(SpeedTotals(words = 3, speakingMs = 10_000), totals)
    }

    @Test fun theBubbleAddsToTheSameTotals() {
        val view = keyboardTake(Field(), seconds = 12)
        waitUntil("the end of the take") { view.shows("Inserted · 0:12") }
        val field = Field()
        FakePairedComputer.polish = { "你好，world" }
        bubbleTake(field, seconds = 8)
        waitUntil("the second take") { totals.words > 3 }
        assertEquals("你好，world", field.text)
        assertEquals(SpeedTotals(words = 6, cjkWords = 2, speakingMs = 20_000), totals)
    }

    @Test fun theBubbleDoesNotCountTextThatDidNotReachTheField() {
        bubbleTake(Field(keepsText = false), seconds = 8)
        waitUntil("the end of the take") { bubbleIsDone }
        assertEquals(SpeedTotals(), totals)
    }

    @Test fun theBubbleDoesNotCountPracticeInMunia() {
        val field = Field()
        bubbleTake(field, seconds = 8, app = context.packageName)
        waitUntil("the end of the take") { bubbleIsDone }
        assertEquals("Hello there, world.", field.text)
        assertEquals(SpeedTotals(), totals)
    }

    @Test fun aPartThatFailedInTheBubbleAddsNoTime() {
        failFirstPart()
        bubbleTake(Field(), seconds = 30)
        waitUntil("the end of the take") { bubbleIsDone }
        assertEquals(SpeedTotals(words = 3, speakingMs = 10_000), totals)
    }

    @Test fun aCancelledTakeIsNotCounted() {
        answerTooLate()
        val field = Field()
        val view = keyboardTake(field, seconds = 30, end = "Cancel")
        waitUntil("the end of the take") { view.shows("Recording cancelled") }
        waitForLateResult()
        assertEquals("", field.text)
        assertEquals(SpeedTotals(), totals)
    }

    @Test fun aTakeCancelledInTheBubbleIsNotCounted() {
        answerTooLate()
        val field = Field()
        bubbleTake(field, seconds = 30, end = BubbleAction.CANCEL)
        waitUntil("the end of the take") { bubbleIsDone }
        waitForLateResult()
        assertEquals("", field.text)
        assertEquals(SpeedTotals(), totals)
    }

    @Test fun aTranslationCountsOnceInTheLanguageThatWentIn() {
        FakePairedComputer.translate = { "你好，世界。" }
        val field = Field()
        val view = keyboardTake(field, seconds = 12, action = "Translate")
        waitUntil("the end of the take") { view.shows("Inserted") }
        assertEquals("你好，世界。", field.text)
        assertEquals(SpeedTotals(words = 4, cjkWords = 4, speakingMs = 12_000), totals)
    }

    /** A take is cut at the first pause after 20 seconds. */
    private fun failFirstPart() {
        FakePairedComputer.transcribe = { milliseconds ->
            if (milliseconds == 20_000L) throw RelayException("host-failed: fake") else "the last part"
        }
        FakePairedComputer.polish = { "The last part." }
    }

    /** The computer already has the first part when the take ends, and answers after that. */
    private fun answerTooLate() {
        firstPartArrived = false
        FakePairedComputer.transcribe = {
            firstPartArrived = true
            takeEnded.await()
            "um hello there world"
        }
    }

    private fun keyboardTake(
        field: Field, seconds: Int, app: String = CHAT, action: String = "Dictate", end: String = "Stop",
    ): View {
        val service = keyboard.get()
        val info = editor(app)
        val view = service.onCreateInputView()
        @Suppress("DEPRECATION")
        service.onCreateInputMethodInterface().startInput(field, info)
        service.onStartInputView(info, false)
        settle()
        microphone.speak(seconds)
        view.click(action)
        waitUntil("the end of the speech") { microphone.finished && firstPartArrived }
        view.click(end)
        takeEnded.countDown()
        return view
    }

    /** The other app has an open keyboard, and the bubble has Android's connection to the field. */
    private fun bubbleTake(field: Field, seconds: Int, app: String = CHAT, end: BubbleAction = BubbleAction.FINISH) {
        val service = bubble.get()
        val chat = window(1, AccessibilityWindowInfo.TYPE_APPLICATION)
        shadowOf(service).setWindows(listOf(chat, window(2, AccessibilityWindowInfo.TYPE_INPUT_METHOD)))
        shadowOf(service).setRootInActiveWindow(AccessibilityNodeInfo().apply {
            packageName = app
            shadowOf(this).setAccessibilityWindowInfo(chat)
            ReflectionHelpers.callInstanceMethod<Unit>(this, "setSealed", ClassParameter.from(Boolean::class.javaPrimitiveType, true))
        })
        ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
        ReflectionHelpers.setField(AccessibilityService::class.java, service, "mInputMethod", service.onCreateInputMethod())
        FakeBubbleConnection.field = field
        shadowOf(service).startInput(editor(app))
        settle()
        microphone.speak(seconds)
        service.act(BubbleAction.DICTATE)
        waitUntil("the microphone service") { shadowOf(context).peekNextStartedService() != null }
        val foreground = Robolectric.buildService(FloatingMicForegroundService::class.java, shadowOf(context).nextStartedService)
        foreground.create().startCommand(0, 1)
        waitUntil("the end of the speech") { microphone.finished && firstPartArrived }
        service.act(end)
        takeEnded.countDown()
    }

    /** The bubble forgets the field when a take is over. */
    private val bubbleIsDone get() = ReflectionHelpers.getField<Any?>(bubble.get(), "recordedInput") == null

    private fun MuniaFloatingService.act(action: BubbleAction) = assertTrue(
        ReflectionHelpers.callInstanceMethod(this, "dispatchAction", ClassParameter.from(BubbleAction::class.java, action)),
    )

    private fun window(id: Int, type: Int) = AccessibilityWindowInfo().also {
        shadowOf(it).setId(id)
        shadowOf(it).setType(type)
        shadowOf(it).setActive(type == AccessibilityWindowInfo.TYPE_APPLICATION)
    }

    private fun editor(app: String) = EditorInfo().apply {
        packageName = app
        inputType = InputType.TYPE_CLASS_TEXT
    }

    private fun View.click(text: String) = assertTrue(find(text)!!.performClick())

    private fun View.shows(text: String) = find(text) != null

    private fun View.find(text: String): View? = when {
        visibility != View.VISIBLE -> null
        this is TextView && this.text.toString() == text -> this
        this is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).find(text) }
        else -> null
    }

    /** Runs Android's clock at a fifth of the real speed, so a busy machine does not hit the app's timeouts. */
    private fun settle() {
        Thread.sleep(5)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
    }

    /** For a result that must not come: two seconds for the app's threads, then a second for its timers. */
    private fun waitForLateResult() {
        repeat(400) { settle() }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
    }

    private fun waitUntil(what: String, done: () -> Boolean) {
        val limit = System.nanoTime() + Duration.ofSeconds(60).toNanos()
        while (!done()) {
            check(System.nanoTime() < limit) { "No sign of $what" }
            settle()
        }
    }

    /** The text field of another app. With [keepsText] off it accepts text and drops it. */
    private inner class Field(private val keepsText: Boolean = true) : BaseInputConnection(View(context), true) {
        val text get() = editable.toString()

        override fun commitText(text: CharSequence, newCursorPosition: Int) =
            !keepsText || super.commitText(text, newCursorPosition)
    }
}

/** A short Cantonese word (580 ms) and silence, every 800 ms. It arrives faster than real time. */
internal class FakeMicrophone : ShadowAudioRecord.AudioRecordSource {
    private val word = checkNotNull(javaClass.getResourceAsStream("/relay-short-cantonese.pcm")).use { it.readBytes() }
        .let { bytes -> ShortArray(bytes.size / 2).also { ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it) } }
    @Volatile private var samples = 0
    @Volatile private var position = 0
    @Volatile private var quietFrom = Int.MAX_VALUE
    @Volatile private var quietUntil = Int.MAX_VALUE
    val finished get() = position == samples

    fun speak(seconds: Int) {
        position = 0
        quietFrom = Int.MAX_VALUE
        quietUntil = Int.MAX_VALUE
        samples = seconds * SAMPLE_RATE
    }

    /** Says nothing more after [speak], in the same take. */
    fun fallSilentFor(milliseconds: Int) {
        quietFrom = samples
        quietUntil = Int.MAX_VALUE
        continueFor(milliseconds)
    }

    /** Speaks again after [fallSilentFor], once that silence was heard. */
    fun speakAgain(milliseconds: Int) {
        check(finished)
        quietUntil = samples
        continueFor(milliseconds)
    }

    /** Speaks on after [speak], in the same take. */
    fun continueFor(milliseconds: Int) {
        samples += milliseconds * (SAMPLE_RATE / 1000)
    }

    override fun readInShortArray(audioData: ShortArray, offsetInShorts: Int, sizeInShorts: Int, isBlocking: Boolean): Int {
        val count = minOf(sizeInShorts, samples - position)
        if (count == 0) Thread.sleep(2)
        for (i in 0 until count) {
            val quiet = position + i in quietFrom until quietUntil
            audioData[offsetInShorts + i] = if (quiet) 0 else word.getOrElse((position + i) % (SAMPLE_RATE * 8 / 10)) { 0 }
        }
        position += count
        return count
    }
}

/** Stands in for the Relay bridge. Speech arrives as a WAV file, a request to polish or translate as JSON. */
@Implements(RelayNative::class)
internal class FakePairedComputer {
    companion object {
        /** Gets the length of the speech in milliseconds. */
        @Volatile var transcribe: (Long) -> String = { "" }
        @Volatile var polish: () -> String = { "" }
        @Volatile var translate: () -> String = { "" }

        @JvmStatic @Implementation
        fun open(seed: ByteArray, host: String, locators: String): Long = 1

        @JvmStatic @Implementation
        fun path(handle: Long): String = "direct"

        @JvmStatic @Implementation
        fun request(handle: Long, wave: ByteArray): String = answer(wave)

        @JvmStatic @Implementation
        fun requestTimed(handle: Long, payload: ByteArray, timeoutMs: Long): String = answer(payload)

        private fun answer(payload: ByteArray): String {
            if (String(payload, 0, 4, Charsets.US_ASCII) == "RIFF")
                return transcribe((payload.size - WAV_HEADER_BYTES) / 2 * 1_000L / SAMPLE_RATE)
            return if (JSONObject(String(payload)).getString("kind") == "translate") translate()
            else JSONObject().put("text", polish()).toString()
        }

        private const val WAV_HEADER_BYTES = 44
    }
}

/** Robolectric reports no free space, and Munia does not record without it. */
@Implements(StorageManager::class)
internal class FakeStorage : ShadowStorageManager() {
    @Implementation
    fun getUuidForPath(path: File): UUID = StorageManager.UUID_DEFAULT

    @Implementation
    fun getAllocatableBytes(storage: UUID): Long = 1_000_000_000
}

/** Robolectric only knows the older form of this call. */
@Implements(AccessibilityService::class)
internal class FakeAccessibility : ShadowAccessibilityService() {
    @Implementation
    fun getRootInActiveWindow(prefetching: Int): AccessibilityNodeInfo? = getRootInActiveWindow()
}

/** The bubble's way into the other app's field. Robolectric's version rejects the null attribute that Android accepts. */
@Implements(className = "com.android.internal.inputmethod.RemoteAccessibilityInputConnection", isInAndroidSdk = false)
internal class FakeBubbleConnection {
    companion object {
        lateinit var field: InputConnection
    }

    @Implementation
    fun commitText(text: CharSequence, newCursorPosition: Int, @Suppress("unused") attribute: TextAttribute?) {
        field.commitText(text, newCursorPosition)
    }

    @Implementation
    fun deleteSurroundingText(before: Int, after: Int) {
        field.deleteSurroundingText(before, after)
    }

    @Implementation
    fun getSurroundingText(before: Int, after: Int, flags: Int) = field.getSurroundingText(before, after, flags)
}
