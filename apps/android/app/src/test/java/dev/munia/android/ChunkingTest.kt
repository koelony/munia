package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChunkingTest {
    private val frame = 320 // 20 ms at 16 kHz, the capture read size
    private val loud = ShortArray(frame) { if (it % 2 == 0) 4000 else -4000 }
    private val quiet = ShortArray(frame) { if (it % 2 == 0) 40 else -40 }

    /** Feeds frames until the chunker asks for a cut; returns the chunk length in ms, or -1. */
    private fun run(chunker: Chunker, frames: Sequence<ShortArray>): Long {
        for (buffer in frames) {
            if (chunker.feed(buffer, buffer.size)) return chunker.samples * 1000 / SAMPLE_RATE
        }
        return -1
    }

    private fun speech(seconds: Double) = generateSequence { loud }.take((seconds * 50).toInt())
    private fun pause(ms: Int) = generateSequence { quiet }.take(ms / 20)

    @Test fun cutsAtTheFirstPauseAfterTwentySeconds() {
        val chunker = Chunker()
        // A pause before 20 s is ignored; the one at 22 s is the cut point once 300 ms long.
        val audio = speech(10.0) + pause(500) + speech(11.5) + pause(1000) + speech(10.0)
        assertEquals(22_300L, run(chunker, audio))
    }

    @Test fun cutsAtTwentyEightSecondsWithoutAPause() {
        assertEquals(28_000L, run(Chunker(), speech(40.0)))
    }

    @Test fun shortPausesDoNotCut() {
        val audio = speech(21.0) + pause(200) + speech(2.0) + pause(280) + speech(10.0)
        assertEquals(28_000L, run(Chunker(), audio))
    }

    @Test fun continuousSilenceCutsAtTwentySeconds() {
        assertEquals(20_000L, run(Chunker(), pause(40_000)))
        val chunker = Chunker()
        assertEquals(20_000L, run(chunker, pause(40_000)))
        chunker.reset()
        assertEquals(0L, chunker.samples)
        assertFalse(chunker.feed(loud, frame))
    }

    @Test fun everyChunkFitsOneHostRequest() {
        val wave = WAVE_HEADER_BYTES + ChunkPolicy.HARD_SECONDS.toLong() * BYTES_PER_SECOND
        assertTrue(wave <= 960_044)
        assertTrue(wave < 1024 * 1024)
    }

    @Test fun stitchesCantoneseWithoutSpacesAndLatinWithSpaces() {
        assertEquals("你好嗎今日天氣好好", stitch(listOf("你好嗎", " 今日天氣好好 ")))
        assertEquals("Hello there. How are you?", stitch(listOf("Hello there.", "How are you?")))
        assertEquals("我哋開會講roadmap 先", stitch(listOf("我哋開會講", "roadmap 先")))
        assertEquals("send the PR之後再傾", stitch(listOf("send the PR", "之後再傾")))
        assertEquals("a b", stitch(listOf("a", "  ", "", "b")))
        assertEquals("", stitch(emptyList()))
    }

    @Test fun ledgerKeepsRecordingOrderAndNamesGaps() {
        val ledger = ChunkLedger()
        ledger.add(ChunkSpan(0, 0, 22_300))
        ledger.add(ChunkSpan(1, 22_300, 50_300))
        ledger.add(ChunkSpan(2, 50_300, 61_000))
        assertEquals(3, ledger.pending)
        ledger.done(2, "third")
        ledger.done(0, "first")
        assertFalse(ledger.complete)
        ledger.failed(1, RelayFailure.TIMEOUT)
        assertTrue(ledger.complete)
        assertEquals("first third", ledger.text())
        val (span, failure) = ledger.gaps().single()
        assertEquals("0:22–0:50", span.label())
        assertEquals(RelayFailure.TIMEOUT, failure)
    }
}
