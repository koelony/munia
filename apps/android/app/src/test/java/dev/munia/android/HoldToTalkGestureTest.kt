package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Plan `hold-to-talk`: what one finger on the bubble means while the setting is on. */
class HoldToTalkGestureTest {
    private val bounds = BubbleBounds(400, 800, 60, 60)
    private val tracker = BubbleTouchTracker(10f, 38f, 16f, 88f, 48f)

    private fun down(canTalk: Boolean = true, canDrag: Boolean = true) =
        tracker.onDown(100f, 100f, 50, 60, 0, canDrag, canTalk)

    @Test fun aStillHoldTalksInsteadOfLifting() {
        down()
        assertFalse(tracker.talkIfHeld(299))
        assertTrue(tracker.talkIfHeld(300))
        assertTrue(tracker.talking)
        assertFalse("starts once", tracker.talkIfHeld(400))
        assertFalse(tracker.liftIfHeld(400))
        assertFalse(tracker.dragging)
        assertEquals("a release after talking is no gesture", BubbleGestureOutcome.NONE, tracker.onUp(100f, 100f, 900))
        assertFalse(tracker.talking)
    }

    @Test fun aWobblingFingerKeepsTalkingAndNeverPicksAnAction() {
        down()
        assertNull(tracker.onMove(112f, 108f, 200, bounds))
        assertTrue(tracker.talkIfHeld(300))
        for ((x, y) in listOf(130f to 110f, 100f to 147f, 60f to 100f)) {
            assertNull(tracker.onMove(x, y, 5_000, bounds))
            assertTrue(tracker.talking)
            assertFalse(tracker.revealHints(x, y))
            assertEquals(BubbleGestureOutcome.NONE, tracker.selection(x, y))
        }
    }

    @Test fun movingAwayAfterASecondOfRecordingCancelsWithoutDragging() {
        for ((x, y) in listOf(100f to 149f, 300f to 100f, 20f to 100f, 400f to 700f)) {
            down()
            assertTrue(tracker.talkIfHeld(BUBBLE_HOLD_MS))
            tracker.recordingStarted(400)
            assertNull("a small drift is fine", tracker.onMove(130f, 130f, 1_390, bounds))
            assertTrue(tracker.talking)
            assertNull("cancels without dragging", tracker.onMove(x, y, 1_400, bounds))
            assertFalse(tracker.talking)
            assertFalse(tracker.dragging)
            assertNull("the bubble doesn't follow", tracker.onMove(x + 50, y + 50, 1_500, bounds))
            assertNull("nor from where it started", tracker.onMove(100f, 100f, 1_900, bounds))
            assertFalse("no second hold", tracker.talkIfHeld(2_300))
            assertFalse(tracker.liftIfHeld(2_300))
            assertFalse(tracker.revealHints(x, y))
            assertEquals(BubbleGestureOutcome.NONE, tracker.selection(x, y))
            assertEquals("no drag, swipe or tap", BubbleGestureOutcome.NONE, tracker.onUp(x, y, 2_400))
        }
        down()
        assertTrue("the next touch starts afresh", tracker.talkIfHeld(BUBBLE_HOLD_MS))
    }

    @Test fun movingAwayInTheFirstSecondOfRecordingDragsTheBubble() {
        // The microphone can open late, or not at all before the finger moves.
        for ((recordingAt, movedAt) in listOf(400L to 1_399L, 2_000L to 2_500L, null to 5_000L)) {
            down()
            assertTrue(tracker.talkIfHeld(BUBBLE_HOLD_MS))
            recordingAt?.let(tracker::recordingStarted)
            assertNull("a small drift keeps talking", tracker.onMove(140f, 100f, movedAt - 10, bounds))
            assertTrue(tracker.talking)
            assertEquals(110 to 60, tracker.onMove(160f, 100f, movedAt, bounds))
            assertTrue(tracker.dragging)
            assertFalse(tracker.talking)
            assertEquals("it stays a drag", 160 to 120, tracker.onMove(210f, 160f, movedAt + 5_000, bounds))
            assertFalse(tracker.talkIfHeld(movedAt + 5_000))
            assertEquals(BubbleGestureOutcome.DRAG, tracker.onUp(210f, 160f, movedAt + 5_100))
        }
    }

    @Test fun aBubbleThatCannotBeDraggedKeepsTalkingForASecond() {
        down(canDrag = false)
        assertTrue(tracker.talkIfHeld(BUBBLE_HOLD_MS))
        tracker.recordingStarted(400)
        assertNull(tracker.onMove(200f, 100f, 1_399, bounds))
        assertTrue(tracker.talking)
        assertNull(tracker.onMove(200f, 100f, 1_400, bounds))
        assertFalse(tracker.talking)
        assertFalse(tracker.dragging)
    }

    @Test fun draggingBeforeHoldActivatesMovesTheBubbleAndBlocksHold() {
        down()
        assertNull(tracker.onMove(125f, 100f, 100, bounds))
        assertEquals(150 to 60, tracker.onMove(200f, 100f, BUBBLE_FLICK_MS, bounds))
        assertTrue(tracker.dragging)
        assertFalse(tracker.talking)
        assertFalse(tracker.talkIfHeld(BUBBLE_HOLD_MS))
        assertEquals(160 to 120, tracker.onMove(210f, 160f, 400, bounds))
        assertEquals(BubbleGestureOutcome.DRAG, tracker.onUp(210f, 160f, 450))
    }

    @Test fun movingBeforeTheHoldKeepsTheOldGestures() {
        down()
        tracker.onMove(100f, 150f, 150, bounds)
        assertFalse(tracker.talkIfHeld(400))
        assertEquals(BubbleGestureOutcome.DOWN, tracker.onUp(100f, 150f, 450))
        down()
        assertEquals("pull to drag", 150 to 60, tracker.onMove(200f, 100f, 260, bounds))
        assertFalse(tracker.talkIfHeld(400))
        down()
        assertEquals(BubbleGestureOutcome.TAP, tracker.onUp(100f, 100f, 200))
    }

    @Test fun aTakeThatEndedByItselfLeavesNothingToDrag() {
        down()
        tracker.talkIfHeld(300)
        tracker.cancel()
        assertNull(tracker.onMove(300f, 300f, 9_000, bounds))
        assertEquals(BubbleGestureOutcome.NONE, tracker.onUp(300f, 300f, 9_100))
    }

    @Test fun withTheSettingOffAHoldLiftsTheBubble() {
        down(canTalk = false)
        assertFalse(tracker.talkIfHeld(300))
        assertTrue(tracker.liftIfHeld(300))
        assertEquals(80 to 60, tracker.onMove(130f, 100f, 400, bounds))
    }

    @Test fun aHoldCanTalkWhereTheBubbleCannotBeDragged() {
        down(canDrag = false)
        assertTrue(tracker.talkIfHeld(300))
    }
}
