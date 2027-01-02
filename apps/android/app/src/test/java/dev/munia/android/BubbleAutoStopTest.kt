package dev.munia.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BubbleAutoStopTest {
    private val window = RelayVoice.WINDOW_SAMPLES
    private val quiet = ShortArray(window)
    private val voice = ShortArray(window) { if (it % 2 == 0) 3000 else -3000 }

    @Test fun silenceCountsOnlyCompleteWindowsAcrossPartialReads() {
        val stop = BubbleAutoStop()
        repeat(199) { stop.feed(quiet, window) }
        stop.feed(quiet, window - 1)
        assertFalse(stop.finished)
        stop.feed(quiet, 1)
        assertTrue(stop.finished)
    }

    @Test fun aSoftWordRestartsTheFourSeconds() {
        val stop = BubbleAutoStop()
        repeat(199) { stop.feed(quiet, window) }
        repeat(10) { stop.feed(ShortArray(window) { 115 }, window) }
        repeat(199) { stop.feed(quiet, window) }
        assertFalse(stop.finished)
        stop.feed(quiet, window)
        assertTrue(stop.finished)
    }

    @Test fun steadyRoomNoiseCanEndATakeButLoudSoundKeepsItOpen() {
        val stop = BubbleAutoStop()
        repeat(250) { stop.feed(voice, window) }
        assertFalse(stop.finished)
        repeat(200) { i -> stop.feed(ShortArray(window) { (230 + i % 40).toShort() }, window) }
        assertTrue(stop.finished)
    }

    @Test fun aRelayCutDoesNotResetThePause() {
        val stop = BubbleAutoStop()
        val chunker = Chunker(autoStop = stop)
        repeat(20 * 50) { assertFalse(chunker.feed(voice, window)) }
        repeat(200) { i ->
            if (chunker.feed(quiet, window)) chunker.reset()
            if (i < 199) assertFalse(stop.finished)
        }
        assertTrue(stop.finished)
        assertTrue(chunker.samples < 4L * SAMPLE_RATE)
    }
}
