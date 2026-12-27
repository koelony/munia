package dev.munia.android

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import java.time.Duration
import java.time.Instant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** The bubble while a popup shows beside it, from the finger to the text field. The microphone, the paired device and the other app are fakes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-mdpi", shadows = [FakePairedComputer::class, FakeStorage::class, FakeAccessibility::class, FakeBubbleConnection::class])
class BubblePopupTest {
    private val context = RuntimeEnvironment.getApplication()
    private val controller = Robolectric.buildService(MuniaFloatingService::class.java)
    private val service: MuniaFloatingService get() = controller.get()
    private val microphone = FakeMicrophone()
    private val field = Field()
    private var downAt = 0L

    @Before fun setUp() {
        ShadowChoreographer.setPaused(true)
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        ShadowAudioRecord.setSourceProvider { microphone }
        val network = context.getSystemService(ConnectivityManager::class.java)
        shadowOf(network).setNetworkCapabilities(network.activeNetwork, ShadowNetworkCapabilities.newInstance())
        // The connection checks outlive a test and keep reading the settings of the first one.
        RelayHealth.withSelection(context) { }
        select(fixturePairing)
        VoicePreferences(context).floatingBubbleEnabled = true
        FakePairedComputer.transcribe = { "spoken words" }
        FakePairedComputer.polish = { "Polished words." }
        FakePairedComputer.translate = { "Translated words." }
        FakeBubbleConnection.field = field
        controller.create()
        openChat()
    }

    @After fun tearDown() {
        controller.destroy()
        // A start that is still on its way outlives the bubble, and would block the next test's microphone.
        repeat(5) { settle() }
        if (shadowOf(context).peekNextStartedService() != null) deliverMicrophoneService()
        advance(3_000)
        select(fixturePairing)
    }

    // --- Every popup, every control ---

    /** Each popup as the user gets it. The key is only for messages. */
    private val popups = linkedMapOf<String, () -> Unit>(
        "no speech" to { silentTake(); assertEquals(FloatingBubbleState.ERROR, state) },
        "retry" to {
            FakePairedComputer.transcribe = { throw RelayException("network: fake") }
            take()
            assertTrue(popup.shows(R.string.relay_retry))
        },
        "open settings" to {
            FakePairedComputer.transcribe = { throw RelayException("not-approved: fake") }
            take()
            assertTrue(popup.shows(R.string.voice_open_setup))
        },
        "copy" to { uninsertedTake("Kept words."); assertTrue(popup.shows(android.R.string.copy)) },
        "note after insertion" to { note() },
    )

    @Test fun aTapStartsDictationWhilePopupShows() = forEachPopup { startsRecording(VoiceMode.DICTATE) { tap() } }

    @Test fun aSwipeDownDictatesWhilePopupShows() = forEachPopup { startsRecording(VoiceMode.DICTATE) { swipe(0f, 90f) } }

    @Test fun aSwipeUpTranslatesWhilePopupShows() = forEachPopup { startsRecording(VoiceMode.TRANSLATE) { swipe(0f, -90f) } }

    @Test fun aSwipeInwardOpensSettingsAndOnlyTextStays() = forEachPopup { name ->
        while (shadowOf(context).nextStartedActivity != null) Unit
        swipe(90f, 0f)
        assertNull("an outward swipe does nothing", shadowOf(context).nextStartedActivity)
        assertTrue(state.hasPopup)
        swipe(-90f, 0f)
        assertEquals(MainActivity.OPEN_SPEECH_SETUP, shadowOf(context).nextStartedActivity.getStringExtra(MainActivity.EXTRA_OPEN))
        assertEquals(if (name == "copy") FloatingBubbleState.RESULT_PENDING else FloatingBubbleState.IDLE, state)
    }

    @Test fun draggingMovesTheBubbleAndItsPopup() = forEachPopup {
        val before = state
        val start = place("expandedPill")
        val bubble = place("compactBubble")
        touch(MotionEvent.ACTION_DOWN)
        advance(BUBBLE_HOLD_MS + 20)
        assertTrue(tracker.dragging)
        move(0f, -60f)
        assertTrue("the popup follows the finger", place("expandedPill").y < start.y)
        move(-200f, -60f)
        assertTrue("on the other half it changes sides", place("expandedPill").x > start.x)
        release(-200f, -60f)
        assertEquals(before, state)
        assertEquals(BubbleEdge.LEFT, VoicePreferences(context).floatingBubbleSide)
        assertTrue(place("compactBubble").x < bubble.x)
        assertTrue("clear of the bubble", place("expandedPill").x >= place("compactBubble").run { x + width })
        assertEquals("inside the screen again", 0, place("expandedPill").flags and WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
    }

    @Test fun screenReadersGetTheIdleActionsOnTheBubbleOnly() = forEachPopup {
        val wanted = listOf(R.id.bubble_dictate, R.id.bubble_translate, R.id.bubble_settings,
            R.id.bubble_move_left, R.id.bubble_move_right, R.id.bubble_move_up, R.id.bubble_move_down)
        fun ids(name: String) = view(name).createAccessibilityNodeInfo().actionList.map { it.id }
        assertTrue(ids("compactBubble").containsAll(wanted))
        assertTrue(ids("expandedPill").none { it in wanted })
        val x = place("expandedPill").x
        assertTrue(view("compactBubble").performAccessibilityAction(R.id.bubble_move_left, null))
        assertTrue("the popup stays and moves along", state.hasPopup && place("expandedPill").x != x)
        startsRecording(VoiceMode.DICTATE) {
            assertTrue(view("compactBubble").performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        }
    }

    @Test fun aNearMissBesideAButtonStartsNothing() = forEachPopup {
        val before = state
        for ((dx, dy) in listOf(0f to 0f, 0f to 90f, 0f to -90f, -90f to 0f)) {
            touch(MotionEvent.ACTION_DOWN, on = "expandedPill")
            advance(40)
            touch(MotionEvent.ACTION_MOVE, dx, dy, on = "expandedPill")
            touch(MotionEvent.ACTION_UP, dx, dy, on = "expandedPill")
            assertEquals(before, state)
            assertNull(ReflectionHelpers.getField<Any?>(service, "pendingTap"))
        }
        touch(MotionEvent.ACTION_DOWN, on = "expandedPill")
        advance(BUBBLE_HOLD_MS + 20)
        assertTrue("holding it moves the bubble", tracker.dragging)
        touch(MotionEvent.ACTION_UP, on = "expandedPill")
    }

    @Test fun theTouchAreasOfBubbleAndPopupNeverOverlap() {
        for (size in listOf(BUBBLE_SIZE_MIN_DP, BUBBLE_SIZE_DEFAULT_DP, BUBBLE_SIZE_MAX_DP)) for (side in BubbleEdge.entries) {
            VoicePreferences(context).apply { floatingBubbleSize = size; floatingBubbleSide = side }
            silentTake()
            val bubble = place("compactBubble")
            val card = place("expandedPill")
            if (side == BubbleEdge.RIGHT) assertTrue("$size $side", card.x + card.width <= bubble.x)
            else assertTrue("$size $side", bubble.x + bubble.width <= card.x)
        }
    }

    // --- Text that is in no field ---

    @Test fun keptTextComesBackAfterATakeThatGoesIn() {
        uninsertedTake("Kept words.")
        field.keepsText = true
        take()
        assertEquals("Polished words.", field.text)
        assertKept("Kept words.")
        assertTrue(popup.shows(R.string.floating_bubble_earlier_text_ready))
        copy()
        assertEquals("Kept words.", clipboard)
        assertEquals(FloatingBubbleState.IDLE, state)
        assertFalse(result.waiting)
    }

    @Test fun keptTextComesBackAfterASilentTakeWithTheReason() {
        uninsertedTake("Kept words.")
        silentTake()
        assertKept("Kept words.")
        assertTrue(popup.shows(R.string.floating_bubble_no_speech))
        advance(20_000)
        assertKept("Kept words.")
    }

    @Test fun keptTextComesBackAfterATakeThatFails() {
        uninsertedTake("Kept words.")
        FakePairedComputer.transcribe = { throw RelayException("network: fake") }
        take()
        assertKept("Kept words.")
        assertTrue(popup.shows(RelayFailure.NETWORK.title()))
        assertTrue(popup.shows(R.string.relay_retry))
        popup.click(R.string.relay_retry)
        assertKept("Kept words.")
        assertFalse("the answered question goes", popup.shows(R.string.relay_retry))
    }

    @Test fun keptTextComesBackAfterACancel() {
        uninsertedTake("Kept words.")
        startsRecording(VoiceMode.DICTATE) { tap() }
        waitUntil("the note about the earlier text") { popup.shows(R.string.floating_bubble_text_kept) }
        assertFalse("not while recording", popup.shows(android.R.string.copy))
        swipe(0f, 90f)
        assertKept("Kept words.")
    }

    @Test fun keptTextSurvivesALostMicrophone() {
        uninsertedTake("Kept words.")
        startsRecording(VoiceMode.DICTATE) { tap() }
        service.onInterrupt()
        assertKept("Kept words.")
        assertTrue(popup.shows(R.string.floating_bubble_mic_failed))
    }

    @Test fun aDoubleTapStartsAndCancelsWithoutLosingText() {
        uninsertedTake("Kept words.")
        tap()
        tap()
        repeat(100) { settle() }
        // The second tap may come before or after the microphone was asked for.
        if (shadowOf(context).peekNextStartedService() != null) deliverMicrophoneService()
        repeat(100) { settle() }
        assertKept("Kept words.")
        startsRecording(VoiceMode.DICTATE) { tap() }
    }

    @Test fun twoTakesThatDidNotGoInAreCopiedTogether() {
        uninsertedTake("First words.")
        uninsertedTake("Second words.")
        assertEquals("First words.\nSecond words.", preview.text.toString())
        assertTrue(popup.shows(context.resources.getQuantityString(R.plurals.floating_bubble_texts_ready, 2, 2)))
        copy()
        assertEquals("First words.\nSecond words.", clipboard)
        assertFalse(result.waiting)
    }

    @Test fun dismissForgetsTheText() {
        uninsertedTake("First words.")
        uninsertedTake("Second words.")
        popup.click(R.string.floating_bubble_dismiss)
        assertEquals(FloatingBubbleState.IDLE, state)
        assertFalse(result.waiting)
        assertNull(clipboard)
        silentTake()
        assertEquals("nothing old comes back", FloatingBubbleState.ERROR, state)
    }

    @Test fun switchingTheBubbleOffForgetsTheText() {
        uninsertedTake("Kept words.")
        startsRecording(VoiceMode.DICTATE) { tap() }
        VoicePreferences(context).floatingBubbleEnabled = false
        settle()
        assertEquals(FloatingBubbleState.HIDDEN, state)
        assertFalse(result.waiting)
    }

    @Test fun keptTextIsHiddenInAPasswordFieldAndReturnsAfterIt() {
        uninsertedTake("Kept words.")
        focus(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        waitUntil("the bubble and its popup to go") { placeOrNull("compactBubble") == null && placeOrNull("expandedPill") == null }
        assertEquals("", preview.text.toString())
        focus(InputType.TYPE_CLASS_TEXT)
        waitUntil("the bubble") { placeOrNull("expandedPill") != null }
        assertKept("Kept words.")
        startsRecording(VoiceMode.DICTATE) { tap() }
    }

    @Test fun aTakeThatEndsInAPasswordFieldKeepsBothTexts() {
        uninsertedTake("Kept words.")
        field.keepsText = true
        startsRecording(VoiceMode.DICTATE) { tap() }
        focus(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        waitUntil("the end of the take") { !busy }
        assertEquals("", field.text)
        focus(InputType.TYPE_CLASS_TEXT)
        assertEquals(listOf("Kept words.", "Polished words."), result.texts)
        assertEquals(FloatingBubbleState.RESULT_PENDING, state)
    }

    // --- Timers ---

    @Test fun theTimerOfAnOldPopupDoesNotTouchTheNextRecordingOrPopup() {
        silentTake()
        advance(3_300)
        startsRecording(VoiceMode.DICTATE) { tap() }
        advance(5_000)
        assertEquals(FloatingBubbleState.RECORDING, state)
        assertNotNull(placeOrNull("expandedPill"))
        FakePairedComputer.transcribe = { "" }
        finish()
        advance(3_300)
        assertEquals("a new popup gets its full time", FloatingBubbleState.ERROR, state)
        advance(400)
        assertEquals(FloatingBubbleState.IDLE, state)
    }

    @Test fun aPopupDoesNotCloseUnderAFingerAndTheTapStillCounts() {
        silentTake()
        advance(3_450)
        startsRecording(VoiceMode.DICTATE) {
            touch(MotionEvent.ACTION_DOWN)
            advance(120)
            assertEquals("the time ran out in between", FloatingBubbleState.ERROR, state)
            release()
        }
    }

    @Test fun aTapThatStartsNothingLeavesThePopupItsTimer() {
        silentTake()
        shadowOf(service).startInput(EditorInfo())
        tap()
        advance(3_600)
        assertFalse(state.hasPopup)
    }

    // --- Takes that cannot work ---

    @Test fun aUsedUpQuotaAnswersWithItsReasonInsteadOfRecording() {
        quotaTake(resetsAt = null)
        val title = context.getString(R.string.hosted_quota_title)
        assertTrue(popup.containsText(title))
        for (press in listOf({ tap() }, { swipe(0f, 90f) }, { swipe(0f, -90f) })) {
            repeatsItsReason(press)
            assertTrue(popup.containsText(title))
        }
        popup.click(R.string.floating_bubble_dismiss)
        startsRecording(VoiceMode.DICTATE) { tap() }
    }

    @Test fun aQuotaThatHasResetOrBelongsToAnotherServiceDoesNotStandInTheWay() {
        quotaTake(resetsAt = Instant.now().minusSeconds(1))
        startsRecording(VoiceMode.DICTATE) { tap() }
        swipe(0f, 90f)
        quotaTake(resetsAt = null)
        select(fixturePairing.copy(locator = "192.168.1.3:1234"))
        startsRecording(VoiceMode.DICTATE) { tap() }
    }

    @Test fun anEndedSessionAnswersWithItsReasonInsteadOfRecording() {
        refusedTake("hosted-sign-in")
        repeatsItsReason { tap() }
        assertTrue(popup.shows(R.string.voice_open_setup))
    }

    @Test fun aPlanWithoutTranslationStillDictates() {
        FakePairedComputer.translate = { throw RelayException("hosted-plan: fake") }
        startsRecording(VoiceMode.TRANSLATE) { swipe(0f, -90f) }
        finish()
        assertEquals(FloatingBubbleState.RESULT_PENDING, state)
        assertKept("spoken words")
        repeatsItsReason { swipe(0f, -90f) }
        startsRecording(VoiceMode.DICTATE) { tap() }
    }

    @Test fun aPlanWithoutPolishingStillDictates() {
        FakePairedComputer.polish = { throw RelayException("hosted-plan: fake") }
        take()
        assertEquals("spoken words", field.text)
        assertEquals("the raw text went in, with a copy on offer", FloatingBubbleState.RESULT_PENDING, state)
        FakePairedComputer.polish = { "Polished words." }
        take()
        assertEquals("text that went in does not come back", FloatingBubbleState.IDLE, state)
    }

    @Test fun keptTextComesBackAloneAfterATakeThatGoesInUnpolished() {
        uninsertedTake("Kept words.")
        field.keepsText = true
        FakePairedComputer.polish = { throw RelayException("network: fake") }
        take()
        assertEquals("spoken words", field.text)
        assertKept("Kept words.")
        assertFalse(popup.containsText("spoken words"))
        copy()
        assertEquals("Kept words.", clipboard)
    }

    @Test fun afterAVisitToSettingsTheNextTakeFindsOut() {
        uninsertedTake("Kept words.")
        refusedTake("hosted-quota")
        assertKept("Kept words.")
        repeatsItsReason { tap() }
        swipe(-90f, 0f)
        assertKept("Kept words.")
        startsRecording(VoiceMode.DICTATE) { tap() }
    }

    @Test fun withoutAServiceEachTapSaysWhy() {
        select(null)
        for (attempt in 1..2) {
            tap()
            waitUntil("the reason") { state == FloatingBubbleState.ERROR }
            repeat(20) { settle() }
            assertTrue(popup.shows(R.string.voice_open_setup))
            assertNull(shadowOf(context).peekNextStartedService())
        }
    }

    @Test fun withoutAMicrophoneTheTextStaysAndThePopupAsksForAccess() {
        uninsertedTake("Kept words.")
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
        tap()
        waitUntil("the question") { popup.shows(R.string.floating_settings_allow_mic) }
        assertKept("Kept words.")
        assertTrue(popup.shows(R.string.floating_bubble_mic_required))
        while (shadowOf(context).nextStartedActivity != null) Unit
        popup.click(R.string.floating_settings_allow_mic)
        assertEquals(Intent(context, MicrophonePermissionActivity::class.java).component, shadowOf(context).nextStartedActivity.component)
        assertKept("Kept words.")
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        startsRecording(VoiceMode.DICTATE) { tap() }
    }

    // --- Helpers ---

    private fun forEachPopup(check: (String) -> Unit) {
        for ((name, show) in popups) try {
            show()
            settle()
            assertTrue(state.hasPopup)
            check(name)
            reset()
        } catch (e: Throwable) {
            throw AssertionError("popup: $name", e)
        }
    }

    private fun reset() {
        VoicePreferences(context).floatingBubbleEnabled = false
        repeat(20) { settle() }
        VoicePreferences(context).apply {
            floatingBubbleSide = BubbleEdge.RIGHT
            floatingBubbleEnabled = true
        }
        field.keepsText = true
        FakePairedComputer.transcribe = { "spoken words" }
        FakePairedComputer.polish = { "Polished words." }
        // A failed take leaves the connection alert on, and then a tap opens its card first.
        ReflectionHelpers.setField(service, "dismissedHealthNotice", null)
        settle()
        assertEquals(FloatingBubbleState.IDLE, state)
    }

    private fun select(host: RelayDevice?) {
        for (app in setOf(context, ReflectionHelpers.getField<Context>(RelayHealth, "app"))) SpeechSetup(app).relay = host
        repeat(20) { settle() }
    }

    private fun silentTake() {
        val heard = FakePairedComputer.transcribe
        FakePairedComputer.transcribe = { "" }
        take()
        FakePairedComputer.transcribe = heard
    }

    /** The field takes the text and drops it, so the bubble offers a copy. */
    private fun uninsertedTake(words: String) {
        field.keepsText = false
        FakePairedComputer.polish = { words }
        take()
        assertEquals(FloatingBubbleState.RESULT_PENDING, state)
        FakePairedComputer.polish = { "Polished words." }
    }

    private fun quotaTake(resetsAt: Instant?) {
        refusedTake("hosted-quota", resetsAt)
        assertEquals(FloatingBubbleState.ERROR, state)
    }

    private fun refusedTake(kind: String, resetsAt: Instant? = null) {
        FakePairedComputer.transcribe = { throw RelayException("$kind: fake", resetsAt) }
        take()
        assertTrue(state.hasPopup)
        FakePairedComputer.transcribe = { "spoken words" }
    }

    private fun repeatsItsReason(press: () -> Unit) {
        val before = state
        press()
        repeat(100) { settle() }
        assertEquals(before, state)
        assertNull("the microphone stays off", shadowOf(context).peekNextStartedService())
    }

    private fun note() {
        ReflectionHelpers.getField<FloatingBubbleStateMachine>(service, "stateMachine").note("Raw text inserted.")
        ReflectionHelpers.callInstanceMethod<Unit>(service, "renderOverlay")
    }

    private fun take() {
        startsRecording(VoiceMode.DICTATE) { tap() }
        finish()
    }

    private fun finish() {
        waitUntil("the end of the speech") { microphone.finished }
        tap()
        waitUntil("the end of the take") { !busy }
        settle()
    }

    private fun startsRecording(mode: VoiceMode, press: () -> Unit) {
        microphone.speak(2)
        press()
        deliverMicrophoneService()
        waitUntil("the recording") {
            state == FloatingBubbleState.RECORDING && !ReflectionHelpers.getField<Boolean>(service, "startingFgs")
        }
        assertEquals(mode, ReflectionHelpers.getField<VoiceMode>(service, "voiceMode"))
    }

    private fun deliverMicrophoneService() {
        waitUntil("the microphone service") { shadowOf(context).peekNextStartedService() != null }
        Robolectric.buildService(FloatingMicForegroundService::class.java, shadowOf(context).nextStartedService)
            .create().startCommand(0, 1)
    }

    private fun assertKept(text: String) {
        assertEquals(FloatingBubbleState.RESULT_PENDING, state)
        assertEquals(text, result.text)
        assertEquals(View.VISIBLE, preview.visibility)
        assertEquals(text, preview.text.toString())
        assertTrue(popup.shows(android.R.string.copy))
        assertTrue(popup.shows(R.string.floating_bubble_dismiss))
    }

    private fun copy() {
        popup.click(android.R.string.copy)
        settle()
    }

    private val clipboard get() = context.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()
    private val state get() = ReflectionHelpers.getField<FloatingBubbleStateMachine>(service, "stateMachine").state
    private val tracker get() = ReflectionHelpers.getField<BubbleTouchTracker>(service, "touchTracker")
    private val result get() = ReflectionHelpers.getField<BubbleResult>(service, "result")
    private val busy get() = state == FloatingBubbleState.RECORDING || state == FloatingBubbleState.PROCESSING
    private val popup get() = view("expandedPill")
    private val preview get() = view("copyPreviewLabel") as TextView
    private fun view(name: String) = ReflectionHelpers.getField<View>(service, name)

    private fun placeOrNull(name: String): WindowManager.LayoutParams? =
        ReflectionHelpers.getField<Map<View, WindowManager.LayoutParams>>(
            ReflectionHelpers.getField<FloatingBubbleWindows>(service, "windows"), "attached",
        )[view(name)]
    private fun place(name: String) = checkNotNull(placeOrNull(name)) { "$name is not on screen" }

    private fun View.shows(text: Int) = shows(context.getString(text))
    private fun View.shows(text: String) = find { it.text.toString() == text } != null
    private fun View.containsText(text: String) = find { text in it.text } != null
    private fun View.click(text: Int) = assertTrue(checkNotNull(find { it.text.toString() == context.getString(text) }).performClick())
    private fun View.find(match: (TextView) -> Boolean): View? = when {
        visibility != View.VISIBLE -> null
        this is TextView && match(this) -> this
        this is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).find(match) }
        else -> null
    }

    /** Another app with an open keyboard. The bubble has Android's connection to its field. */
    private fun openChat() {
        val chat = window(1, AccessibilityWindowInfo.TYPE_APPLICATION)
        shadowOf(service).setWindows(listOf(chat, window(2, AccessibilityWindowInfo.TYPE_INPUT_METHOD)))
        shadowOf(service).setRootInActiveWindow(AccessibilityNodeInfo().apply {
            packageName = CHAT_APP
            shadowOf(this).setAccessibilityWindowInfo(chat)
            ReflectionHelpers.callInstanceMethod<Unit>(this, "setSealed", ClassParameter.from(Boolean::class.javaPrimitiveType, true))
        })
        ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
        ReflectionHelpers.setField(AccessibilityService::class.java, service, "mInputMethod", service.onCreateInputMethod())
        focus(InputType.TYPE_CLASS_TEXT)
    }

    private fun focus(type: Int) {
        shadowOf(service).startInput(EditorInfo().apply {
            packageName = CHAT_APP
            inputType = type
        })
        settle()
    }

    private fun window(id: Int, type: Int) = AccessibilityWindowInfo().also {
        shadowOf(it).setId(id)
        shadowOf(it).setType(type)
        shadowOf(it).setActive(type == AccessibilityWindowInfo.TYPE_APPLICATION)
    }

    private fun tap() {
        touch(MotionEvent.ACTION_DOWN)
        advance(60)
        release()
    }

    private fun swipe(dx: Float, dy: Float) {
        touch(MotionEvent.ACTION_DOWN)
        advance(40)
        move(dx / 2, dy / 2)
        advance(40)
        move(dx, dy)
        release(dx, dy)
    }

    private fun move(dx: Float, dy: Float) = touch(MotionEvent.ACTION_MOVE, dx, dy)
    private fun release(dx: Float = 0f, dy: Float = 0f) = touch(MotionEvent.ACTION_UP, dx, dy)

    private fun touch(action: Int, dx: Float = 0f, dy: Float = 0f, on: String = "compactBubble") {
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) downAt = now
        val event = MotionEvent.obtain(downAt, now, action, 300f + dx, 300f + dy, 0)
        view(on).dispatchTouchEvent(event)
        event.recycle()
    }

    private fun advance(milliseconds: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(milliseconds))

    /** Runs Android's clock at a fifth of the real speed, so that popups do not time out on a busy machine. */
    private fun settle() {
        Thread.sleep(5)
        advance(1)
    }

    private fun waitUntil(what: String, done: () -> Boolean) {
        val limit = System.nanoTime() + Duration.ofSeconds(8).toNanos()
        while (!done()) {
            check(System.nanoTime() < limit) { "No sign of $what; state=$state field=${field.text}" }
            settle()
        }
    }

    /** The text field of another app. With [keepsText] off it accepts text and drops it. */
    private inner class Field : BaseInputConnection(View(context), true) {
        @Volatile var keepsText = true
        val text get() = editable.toString()

        override fun commitText(text: CharSequence, newCursorPosition: Int) =
            !keepsText || super.commitText(text, newCursorPosition)
    }

    private companion object {
        const val CHAT_APP = "com.example.chat"
    }
}
