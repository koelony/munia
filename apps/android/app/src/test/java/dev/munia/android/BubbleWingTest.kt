package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The wing moves the bubble and opens its menu, without taking touches meant for the bubble. */
class BubbleWingTest {
    private val sizes = listOf(38f, 46f, 64f)
    private val bounds = BubbleBounds(400, 800, 60, 60)
    private val tracker = BubbleTouchTracker(10f, 38f, 16f, 88f, 48f)

    private fun down() = tracker.onDown(100f, 100f, 50, 60, 0, canDrag = true, canTalk = false, wing = true)

    @Test fun theWingFollowsTheFingerAtOnceWhereTheBubbleNeedsALongPull() {
        down()
        assertNull("a trembling finger is still a tap", tracker.onMove(106f, 104f, 20, bounds))
        assertEquals(50 + 12 to 60, tracker.onMove(112f, 100f, 40, bounds))
        assertTrue(tracker.dragging)
        assertEquals("returning to the start still drops it", BubbleGestureOutcome.DRAG, tracker.onUp(100f, 100f, 300))

        tracker.onDown(100f, 100f, 50, 60, 0, canDrag = true)
        assertNull(tracker.onMove(112f, 100f, 40, bounds))
    }

    @Test fun aStillFingerOnTheWingIsATapHoweverLongItRests() {
        for (time in listOf(40L, BUBBLE_HOLD_MS, 2_000L)) {
            down()
            assertFalse(tracker.liftIfHeld(time))
            assertFalse(tracker.talkIfHeld(time))
            assertEquals(BubbleGestureOutcome.TAP, tracker.onUp(103f, 102f, time))
        }
        down()
        assertEquals("a fast drag can end without a move event", BubbleGestureOutcome.DRAG, tracker.onUp(100f, 145f, 60))
    }

    @Test fun theTouchAreaReachesTheEdgeAndIsNeverBelow48Dp() {
        for (size in sizes) for (tucked in listOf(false, true)) {
            val area = BubbleWing.area(size, tucked)
            val tuck = if (tucked) size * BUBBLE_TUCK_FRACTION else 0f
            assertTrue(area.outer - area.inner >= 48f && area.bottom - area.top >= 48f)
            assertEquals("ends at the screen edge", size * (.5f + BubbleWing.MARGIN), area.outer + tuck, .01f)
        }
    }

    @Test fun aFingertipAroundTheVisibleWingHitsItAndTheBirdKeepsTheRest() {
        for (size in sizes) {
            // The resting wing shows around (21, -23) for a bubble of 52.
            val unit = size / 52f
            val area = BubbleWing.area(size, tucked = false)
            for (dx in -12..12) for (dy in -12..12) if (dx * dx + dy * dy <= 144) {
                val x = 21f * unit + dx
                val y = -23f * unit + dy
                val inBubble = maxOf(kotlin.math.abs(x), kotlin.math.abs(y)) <= bubbleTouchDp(size.toInt()) / 2f
                val hit = if (inBubble) BubbleWing.owns(x, y, size, false)
                    else x in area.inner..area.outer && y in area.top..area.bottom || x > area.outer
                if (size >= 46f) assertTrue("$size $dx $dy", hit)
            }
            for ((x, y) in listOf(0f to 0f, 0f to -20f, -20f to -10f, 20f to 0f, 10f to 20f)) {
                assertFalse(BubbleWing.owns(x * unit, y * unit, size, false))
            }
            assertFalse(BubbleWing.owns(0f, 0f, size, true))
            assertTrue(BubbleWing.owns(0f, -20f * unit, size, true))
        }
    }

    @Test fun eachMenuActionHasAnAreaOfAtLeast48DpAndTheCentreCloses() {
        for (size in sizes) {
            val d = BubbleMenu.distance(size)
            for ((action, x, y) in listOf(Triple(BubbleAction.TRANSLATE, 0f, -d), Triple(BubbleAction.DICTATE, 0f, d),
                Triple(BubbleAction.SETTINGS, d, 0f))) {
                for (dx in listOf(-24f, 0f, 24f)) for (dy in listOf(-24f, 0f, 24f)) {
                    assertEquals("$size $action $dx $dy", action, BubbleMenu.action(x + dx, y + dy, size))
                }
            }
            assertNull(BubbleMenu.action(0f, 0f, size))
            assertNull(BubbleMenu.action(size / 2f, 0f, size))
            assertNull(BubbleMenu.action(d + 40f, 0f, size))
            assertNotNull("its label counts too", BubbleMenu.action(80f, -d, size))
        }
    }

    @Test fun theBubbleLeavesRoomForItsWingOnBothEdges() {
        val room = BubbleBounds(1080, 2400, 132, 132, horizontalMargin = 16, visibleSize = 126)
        for (edge in BubbleEdge.entries) {
            val cx = BubbleGeometry.centerX(room, edge, 126f)
            val gap = if (edge == BubbleEdge.RIGHT) 1080 - cx - 63 else cx - 63
            assertEquals(16f, gap, 0f)
            assertEquals(cx, BubbleGeometry.positionForEdge(edge, 900, room).x + 66f, .01f)
        }
    }
}
