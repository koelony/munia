package dev.munia.android

import android.Manifest
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** Plan `hold-to-talk`: whole holds, from the finger to the text field. The microphone, the paired device and the other app are fakes. */
@Config(sdk = [35], shadows = [FakePairedComputer::class, FakeStorage::class, FakeAccessibility::class, FakeBubbleConnection::class])
class HoldToTalkTest : HoldFixture() {
    private val requests = AtomicInteger()
    private val polishes = AtomicInteger()

    /** The words the fake device hears: one more for each second of audio. */
    private fun heard(milliseconds: Long) = (1..maxOf(1, (milliseconds / 1000).toInt())).joinToString(" ") { "word$it" }

    override fun chooseHost() {
        SpeechSetup(context).relay = fixturePairing
        FakePairedComputer.transcribe = { requests.incrementAndGet(); heard(it) }
        FakePairedComputer.polish = { polishes.incrementAndGet(); "Polished words." }
    }

    @Test fun textAppearsWhileHoldingAndIsPolishedOnceOnRelease() {
        field.start("Hi.")
        openChat()
        press()
        speakUntilText()
        assertEquals("Hi. word1", field.text)
        microphone.continueFor(3_000)
        waitUntil("more quick text") { field.text.length > "Hi. word1".length }
        assertEquals("polish waits for the release", 0, polishes.get())
        assertEquals("nothing counts yet", SpeedTotals(), totals)
        release()
        waitUntil("the polished text") { idle && field.text == "Hi. Polished words." }
        assertEquals(1, polishes.get())
        assertEquals("counted once", 2, totals.words)
    }

    @Test fun aPauseSettlesTheTextOnAPairedDeviceToo() {
        val lengths = java.util.concurrent.CopyOnWriteArrayList<Long>()
        FakePairedComputer.transcribe = { lengths += it; heard(it) }
        openChat()
        press()
        microphone.speak(6)
        waitUntil("the phrase") { microphone.finished }
        microphone.fallSilentFor(1_000)
        waitUntil("the settled text") { microphone.finished && field.text.contains("word6") }
        repeat(60) { settle() }
        val settled = field.text
        val before = lengths.size
        microphone.speakAgain(1_000)
        waitUntil("new quick text") { field.text.startsWith(settled) && field.text.length > settled.length }
        waitUntil("the end of the speech") { microphone.finished }
        repeat(60) { settle() }
        assertTrue("only the new speech is sent: $lengths", lengths.drop(before).all { it <= 3_600 })
        release()
        waitUntil("the polished text") { idle && field.text == "Polished words." }
        assertTrue("release sends only the short ending: $lengths", lengths.drop(before).all { it <= 1_600 })
        assertEquals(1, polishes.get())
    }

    @Test fun whenAPairedDeviceIsSlowALongPartEndsAtAShortPause() {
        val lengths = java.util.concurrent.CopyOnWriteArrayList<Long>()
        FakePairedComputer.transcribe = {
            lengths += it
            val until = SystemClock.uptimeMillis() + 700
            while (SystemClock.uptimeMillis() < until) Thread.sleep(2)
            heard(it)
        }
        openChat()
        press()
        microphone.speak(7)
        waitUntil("a slow answer and a request for the whole part") { microphone.finished && lengths.any { it >= 6_500 } }
        val before = lengths.size
        // Every word of the fake speech ends with a short pause.
        microphone.continueFor(5_000)
        waitUntil("a request for the next part alone") { microphone.finished && lengths.drop(before).any { it <= 5_000 } }
        release()
        waitUntil("the text") { idle && field.text == "Polished words." }
    }

    @Test fun withoutPolishThePairedDeviceIsAskedForNothingMore() {
        VoicePreferences(context).polishHold = false
        openChat()
        press()
        speakUntilText()
        waitUntil("the end of the speech") { microphone.finished }
        release()
        waitUntil("the transcript") { idle && field.text.startsWith("word1") }
        assertEquals(0, polishes.get())
        assertTrue(totals.words > 0)
    }

    @Test fun movingAsSoonAsAHoldStartsDragsTheBubble() = dragEarly(spoken = false)

    @Test fun movingInTheFirstSecondOfSpeechDragsTheBubbleAndDropsTheText() = dragEarly(spoken = true)

    private fun dragEarly(spoken: Boolean) {
        field.start("Mine")
        openChat()
        val before = checkNotNull(dock())
        press()
        assertTrue("hold-to-talk is active", tracker.talking)
        if (spoken) speakUntilText()
        move(-90f, -120f, heldMs = 900)
        assertFalse(busy)
        assertFalse(tracker.talking)
        assertTrue("the bubble follows the finger", tracker.dragging)
        assertEquals("nothing says cancelled", FloatingBubbleState.IDLE, state)
        move(-100f, -130f, heldMs = 3_000)
        assertTrue(tracker.dragging)
        release(-100f, -130f)
        assertTrue("the bubble moved", dock() != before)
        waitUntil("the quick text to go") { field.text == "Mine" }
        repeat(100) { settle() }
        assertTrue(idle)
        assertEquals("Mine", field.text)
        assertEquals(0, polishes.get())
    }

    @Test fun pullingBeforeHoldActivationDragsTheBubbleWithoutStartingHold() {
        openChat()
        val before = checkNotNull(dock())
        touch(MotionEvent.ACTION_DOWN)
        move(-40f, -40f, heldMs = 100)
        move(-120f, -120f, heldMs = BUBBLE_FLICK_MS + 10)
        advance(100)
        assertTrue("dragging started before hold", tracker.dragging)
        assertFalse("hold-to-talk never activated", tracker.talking)
        assertEquals(FloatingBubbleState.IDLE, state)
        release(-120f, -120f)
        assertTrue("the bubble moved", dock() != before)
        assertEquals(0, requests.get())
    }

    @Test fun movingAwayAfterASecondCancelsOnTheRight() = cancelOnDrag(BubbleEdge.RIGHT, heldMs = 2_010)

    @Test fun movingAwayAfterASecondCancelsOnTheLeft() = cancelOnDrag(BubbleEdge.LEFT, heldMs = 2_010)

    @Test fun movingAwayLateOnlyCancels() = cancelOnDrag(BubbleEdge.RIGHT, heldMs = 9_000)

    private fun cancelOnDrag(edge: BubbleEdge, heldMs: Long) {
        VoicePreferences(context).floatingBubbleSide = edge
        field.start("Mine")
        openChat()
        val dock = dock()
        assertEquals(edge, dock?.edge)
        press()
        speakUntilText()
        move(20f, -20f, heldMs = heldMs - 10)
        assertEquals("a small drift keeps recording", FloatingBubbleState.RECORDING, state)
        val inward = -200f * edge.outward
        move(inward, -120f, heldMs = heldMs)
        assertFalse(busy)
        assertFalse(tracker.dragging)
        assertEquals(context.getString(R.string.hold_to_talk_cancelled), label("feedbackTitle").text.toString())
        val asked = requests.get()
        microphone.continueFor(3_000)
        waitUntil("the quick text to go") { field.text == "Mine" }
        move(0f, 0f)
        advance(400)
        assertFalse("the same touch starts nothing", busy)
        release(inward, 200f)
        assertEquals("the bubble stays", dock, dock())
        assertEquals(edge, VoicePreferences(context).floatingBubbleSide)
        repeat(400) { settle() }
        assertTrue("the note goes by itself", idle)
        assertEquals("nothing comes later", "Mine", field.text)
        assertTrue("nothing is sent after the cancel", requests.get() <= asked + 1)
        assertEquals(0, polishes.get())
        assertEquals(SpeedTotals(), totals)
        assertFalse("nothing is offered for copying", result.pending)
    }

    @Test fun afterACancelTheNextTouchWorksAtOnce() {
        openChat()
        press()
        speakUntilText()
        move(-200f, 0f, heldMs = 2_010)
        release(-200f, 0f)
        waitUntil("the quick text to go") { field.text == "" }
        assertEquals(FloatingBubbleState.RESULT_NOTICE, state)
        touch(MotionEvent.ACTION_DOWN)
        advance(80)
        release()
        startForeground()
        waitUntil("the recording of a tap") { state == FloatingBubbleState.RECORDING }
        microphone.speak(2)
        waitUntil("the end of the speech") { microphone.finished }
        touch(MotionEvent.ACTION_DOWN)
        advance(80)
        release()
        waitUntil("the polished text") { idle && field.text == "Polished words." }

        field.clear()
        press()
        speakUntilText()
        move(-200f, 0f, heldMs = 2_010)
        release(-200f, 0f)
        waitUntil("the quick text to go") { field.text == "" }
        press()
        speakUntilText()
        release()
        waitUntil("the text of the next hold") { idle && field.text == "Polished words." }
    }

    @Test fun aSecondFingerNeitherCancelsNorRestartsAHold() {
        openChat()
        press()
        speakUntilText()
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        touch(MotionEvent.ACTION_POINTER_DOWN or second, pointers = 2, heldMs = 2_100)
        assertEquals(FloatingBubbleState.RECORDING, state)
        touch(MotionEvent.ACTION_MOVE, -200f, 0f, pointers = 2, heldMs = 2_200)
        assertFalse("the first finger cancels", busy)
        touch(MotionEvent.ACTION_POINTER_UP or second, -200f, 0f, pointers = 2, heldMs = 2_300)
        touch(MotionEvent.ACTION_POINTER_DOWN or second, -200f, 0f, pointers = 2, heldMs = 2_400)
        advance(400)
        assertFalse(busy)
        assertFalse(tracker.dragging)
        release(-200f, 0f)
        repeat(100) { settle() }
        assertFalse(busy)
        assertEquals("", field.text)
    }

    @Test fun aNaturalWobbleKeepsRecording() {
        openChat()
        press()
        speakUntilText()
        for (step in 1..5) move(step * 6f, step * 5f)
        assertEquals(FloatingBubbleState.RECORDING, state)
        release()
        waitUntil("the polished text") { idle && field.text == "Polished words." }
    }

    @Test fun autoStopFinishesATapOnce() = finishAfterPause(0f)

    @Test fun autoStopFinishesASwipeDownOnce() = finishAfterPause(180f)

    @Test fun autoStopFinishesASwipeUpWithTranslation() = finishAfterPause(-180f)

    private fun finishAfterPause(dy: Float) {
        VoicePreferences(context).bubbleAutoStop = true
        FakePairedComputer.translate = { "Translated." }
        openChat()
        touch(MotionEvent.ACTION_DOWN)
        advance(80)
        release(dy = dy)
        startForeground()
        waitUntil("recording") { state == FloatingBubbleState.RECORDING }
        microphone.speak(2)
        waitUntil("speech") { microphone.finished }
        microphone.fallSilentFor(2_000)
        waitUntil("short pause") { microphone.finished }
        assertEquals(FloatingBubbleState.RECORDING, state)
        microphone.speakAgain(1_000)
        waitUntil("resumed speech") { microphone.finished }
        microphone.fallSilentFor(4_000)
        val expected = if (dy < 0) "Translated." else "Polished words."
        waitUntil("automatic finish") { idle && field.text == expected }
        assertEquals(1, requests.get())
        assertEquals(if (dy < 0) 0 else 1, polishes.get())
    }

    @Test fun autoStopFromInitialSilenceInsertsNothing() {
        VoicePreferences(context).bubbleAutoStop = true
        openChat()
        touch(MotionEvent.ACTION_DOWN)
        advance(80)
        release()
        startForeground()
        waitUntil("recording") { state == FloatingBubbleState.RECORDING }
        microphone.fallSilentFor(4_000)
        waitUntil("automatic stop without speech") { !busy }
        assertEquals("", field.text)
        assertEquals(0, requests.get())
    }

    @Test fun aManualStopBeforeAutoStopStillFinishesOnce() {
        VoicePreferences(context).bubbleAutoStop = true
        openChat()
        touch(MotionEvent.ACTION_DOWN)
        advance(80)
        release()
        startForeground()
        microphone.speak(2)
        waitUntil("speech") { microphone.finished }
        microphone.fallSilentFor(2_000)
        waitUntil("pause") { microphone.finished }
        touch(MotionEvent.ACTION_DOWN)
        advance(80)
        release()
        waitUntil("manual finish") { idle && field.text == "Polished words." }
        assertEquals(1, requests.get())
        assertEquals(1, polishes.get())
    }

    @Test fun autoStopNeverEndsAHold() {
        VoicePreferences(context).bubbleAutoStop = true
        openChat()
        press()
        speakUntilText()
        microphone.fallSilentFor(5_000)
        waitUntil("long hold pause") { microphone.finished }
        assertEquals(FloatingBubbleState.RECORDING, state)
        release()
        waitUntil("release") { idle }
    }

    @Test fun tapStillStartsAndStops() {
        openChat()
        touch(MotionEvent.ACTION_DOWN)
        advance(80)
        release()
        startForeground()
        waitUntil("the recording") { state == FloatingBubbleState.RECORDING }
        microphone.speak(3)
        waitUntil("the end of the speech") { microphone.finished }
        microphone.fallSilentFor(5_000)
        waitUntil("long pause with auto stop off") { microphone.finished }
        assertEquals(FloatingBubbleState.RECORDING, state)
        assertEquals("a tap shows no quick text", "", field.text)
        assertEquals(0, requests.get())
        touch(MotionEvent.ACTION_DOWN)
        advance(80)
        release()
        waitUntil("the polished text") { idle && field.text == "Polished words." }
    }

    @Test fun wordsTypedDuringTheHoldStayAndThePolishedTextIsOffered() {
        openChat()
        press()
        speakUntilText()
        field.commitText("!", 1)
        microphone.continueFor(3_000)
        release()
        waitUntil("the copy card") { state == FloatingBubbleState.RESULT_PENDING }
        assertEquals("word1!", field.text)
        assertEquals("Polished words.", result.text)
        assertEquals("text that did not go in is not counted", SpeedTotals(), totals)
    }

    @Test fun whenPolishFailsTheTranscriptStays() {
        FakePairedComputer.polish = { throw RelayException("host-failed: fake") }
        openChat()
        press()
        speakUntilText()
        microphone.continueFor(2_000)
        waitUntil("the end of the speech") { microphone.finished }
        release()
        waitUntil("the end of the hold") { !busy }
        assertEquals("word1 word2 word3", field.text)
        assertEquals(3, totals.words)
    }

    @Test fun aHostThatFailsAtTheEndLeavesTheQuickText() {
        openChat()
        press()
        speakUntilText()
        FakePairedComputer.transcribe = { throw RelayException("host-failed: fake") }
        release()
        waitUntil("the copy card") { state == FloatingBubbleState.RESULT_PENDING }
        assertEquals("word1", field.text)
        assertEquals("word1", result.text)
        assertEquals(0, polishes.get())
    }

    @Test fun aReleaseBeforeAnySpeechInsertsNothingAndSaysNothing() {
        field.start("Hi")
        openChat()
        press()
        advance(200)
        release()
        waitUntil("the end of the hold") { !busy }
        assertEquals(FloatingBubbleState.IDLE, state)
        assertEquals("Hi", field.text)
        assertEquals(0, requests.get())
    }

    @Test fun aTouchAndroidTakesAwayKeepsTheWords() {
        openChat()
        press()
        speakUntilText()
        touch(MotionEvent.ACTION_CANCEL)
        waitUntil("the polished text") { idle && field.text == "Polished words." }
    }

    @Test fun aSecondFingerChangesNothing() {
        openChat()
        press()
        speakUntilText()
        touch(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), pointers = 2)
        assertEquals(FloatingBubbleState.RECORDING, state)
        touch(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), pointers = 2)
        assertEquals(FloatingBubbleState.RECORDING, state)
        touch(MotionEvent.ACTION_POINTER_UP, pointers = 2)
        assertEquals("the first finger ends the hold", FloatingBubbleState.PROCESSING, state)
        waitUntil("the polished text") { idle && field.text == "Polished words." }
    }

    @Test fun aNewHoldKeepsTheLastTranscriptAndStartsAtOnce() {
        val polishing = CountDownLatch(1)
        FakePairedComputer.polish = { polishes.incrementAndGet(); polishing.await(); "Too late." }
        openChat()
        press()
        speakUntilText()
        release()
        waitUntil("polish") { polishes.get() == 1 }
        press()
        assertEquals(FloatingBubbleState.RECORDING, state)
        assertEquals("word1", field.text)
        FakePairedComputer.polish = { "Second." }
        polishing.countDown()
        speakUntilText { field.text != "word1" }
        release()
        waitUntil("the second text") { idle && field.text == "word1 Second." }
    }

    @Test fun leavingTheFieldEndsTheHoldAndKeepsTheWords() {
        openChat()
        press()
        speakUntilText()
        shadowOf(service).setWindows(emptyList())
        shadowOf(service).setRootInActiveWindow(null)
        ReflectionHelpers.callInstanceMethod<Unit>(service, "hideForFocus",
            ClassParameter.from(String::class.java, "no_editable_focus"))
        waitUntil("the end of the hold") { !busy }
        assertEquals("word1", field.text)
        assertEquals("Polished words.", result.text)
    }

    @Test fun aLostMicrophoneKeepsTheQuickText() {
        openChat()
        press()
        speakUntilText()
        service.onInterrupt()
        assertEquals(FloatingBubbleState.ERROR, state)
        release()
        repeat(100) { settle() }
        assertEquals("word1", field.text)
        assertFalse(result.pending)
    }

    @Test fun switchingTheBubbleOffKeepsWhatIsInTheField() {
        openChat()
        press()
        speakUntilText()
        VoicePreferences(context).floatingBubbleEnabled = false
        repeat(100) { settle() }
        assertEquals("word1", field.text)
        assertEquals(0, polishes.get())
    }

    @Test fun shortDraftLeavesRoomForTheMeterAndClockOutsideTheField() {
        FakePairedComputer.transcribe = { "你好" }
        field.answers = false
        openChat()
        press()
        val draft = label("quickLabel")
        speakUntilText { draft.text.toString() == "你好" }
        val pill = draft.parent as View
        val params = pill.layoutParams
        pill.measure(View.MeasureSpec.makeMeasureSpec(params.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(params.height, View.MeasureSpec.EXACTLY))
        pill.layout(0, 0, params.width, params.height)
        val timer = label("timerLabel")
        val meter = ReflectionHelpers.getField<View>(service, "levelMeter")
        val row = timer.parent as View
        assertTrue(meter.width > 0 && timer.left >= meter.right)
        assertTrue(timer.width >= timer.paint.measureText(timer.text.toString()))
        assertTrue(row.left + timer.right <= pill.width - pill.paddingRight)
        assertTrue(draft.top >= row.bottom && draft.bottom <= pill.height - pill.paddingBottom)
        microphone.fallSilentFor(1_200)
        waitUntil("the confirmed phrase") { label("detailLabel").text == context.getString(R.string.hold_phrase_confirmed) }
        assertEquals("你好", draft.text.toString())
        assertEquals("", field.text)
        release()
    }

    @Test fun aFieldThatDoesNotAnswerGetsItsTextOnceAndThePreviewShowsBesideTheBubble() {
        field.answers = false
        openChat()
        press()
        microphone.speak(1)
        waitUntil("the preview") { label("quickLabel").text.toString() == "word1" }
        assertEquals("", field.text)
        val polishing = CountDownLatch(1)
        FakePairedComputer.polish = { polishing.await(); "Polished words." }
        release()
        waitUntil("polish") { label("rawButton").visibility == View.VISIBLE }
        assertEquals(View.VISIBLE, label("quickLabel").visibility)
        assertTrue("the preview keeps clear of the edge", (label("quickLabel").parent as View).paddingBottom > 0)
        polishing.countDown()
        waitUntil("the end of the hold") { !busy }
        assertEquals("Polished words.", field.text)
    }

    @Test fun withoutAMicrophonePermissionPullingStillMovesTheBubbleWhileHoldShowsTheError() {
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
        openChat()
        touch(MotionEvent.ACTION_DOWN)
        move(-40f, -40f, heldMs = 100)
        move(-120f, -120f, heldMs = BUBBLE_FLICK_MS + 10)
        assertEquals(FloatingBubbleState.IDLE, state)
        assertTrue(tracker.dragging)
        release(-120f, -120f)

        press(waitForMicrophone = false)
        waitUntil("the message") { state == FloatingBubbleState.ERROR }
        move(-90f, -120f, heldMs = 500)
        assertEquals(FloatingBubbleState.ERROR, state)
        assertFalse(tracker.dragging)
        release(-90f, -120f)
    }

    @Test fun afterTheTimeLimitMovingTheFingerCancelsNothing() {
        openChat()
        press()
        microphone.speak(RECORDING_LIMIT_SECONDS)
        waitUntil("the limit") { state == FloatingBubbleState.PROCESSING }
        move(-90f, -120f)
        assertFalse(tracker.dragging)
        release(-90f, -120f)
        waitUntil("the polished text") { idle && field.text == "Polished words." }
    }
}
