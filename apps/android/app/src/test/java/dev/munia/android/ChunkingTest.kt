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

    /** A steady tone-like level in dBFS, over a room at [room] dBFS. */
    private fun level(db: Double, seconds: Double, room: Double = -65.0): Sequence<ShortArray> {
        val rms = 32768 * Math.sqrt(Math.pow(10.0, db / 10) + Math.pow(10.0, room / 10))
        return generateSequence { ShortArray(frame) { if (it % 2 == 0) rms.toInt().toShort() else (-rms).toInt().toShort() } }
            .take((seconds * 50).toInt())
    }
    private fun live(ready: () -> Boolean = { true }) = Chunker(live = LivePhrase(ready))

    @Test fun liveCutsAtThePauseBetweenPhrasesOnceTheChunkHasContext() {
        // The pause at 3 s comes too early: short chunks lose punctuation. The one at 10 s is used.
        val audio = speech(3.0) + pause(1000) + speech(6.0) + pause(1000) + speech(3.0)
        assertEquals(10_300L, run(live(), audio))
        val hesitation = speech(3.0) + pause(1000) + speech(6.0) + pause(280) + speech(2.0) + pause(1000)
        assertEquals(12_580L, run(live(), hesitation))
    }

    @Test fun liveNeedsEnoughVoiceForTheHostToTrustAnyWords() {
        // Under 1.5 s of voice, the host discards phrases such as "Thank you." as invented.
        assertEquals(20_000L, run(live(), speech(1.4) + pause(30_000)))
        assertEquals(8_000L, run(live(), speech(1.6) + pause(30_000)))
    }

    @Test fun liveWaitsWhileTheVoiceCheckWouldDiscardTheChunk() {
        // Without quiet audio, unbroken speech is its own noise floor.
        assertEquals(-1L, run(live(), speech(9.0) + pause(500) + speech(1.0)))
        // Speech 7 dB above a noisy room is too close to it, although it is over the pause level.
        val room = -38.0
        fun faint() = level(-31.0, 4.0, room) + level(-90.0, 0.7, room) + level(-31.0, 4.0, room) + level(-90.0, 1.0, room)
        assertEquals(-1L, run(live(), faint()))
        assertEquals(12_000L, run(live(), faint() + level(-20.0, 2.0, room) + level(-90.0, 1.0, room)))
    }

    @Test fun aSoftlySpokenWordIsNotAPauseAndIsNeverRepeated() {
        val chunker = live()
        val audio = speech(4.0) + pause(1000) + speech(4.0) + level(-40.0, 0.8) + pause(1000)
        assertEquals(10_100L, run(chunker, audio))
        assertEquals(SAMPLE_RATE * 300 / 1000, chunker.reset())

        val soft = live { false }
        assertEquals(20_300L, run(soft, speech(10.0) + pause(1000) + speech(9.0) + level(-40.0, 1.0)))
        assertEquals("the normal cut fell inside a soft word", 0, soft.reset())
    }

    @Test fun liveSilenceWaitsForTheNormalCut() {
        assertEquals(20_000L, run(live(), pause(40_000)))
    }

    @Test fun liveFallsBackToLongChunksWhileTheHostIsBehind() {
        val audio = speech(10.0) + pause(500) + speech(11.5) + pause(1000)
        assertEquals(22_300L, run(live { false }, audio))
        var ready = false
        val chunker = live { ready }
        assertEquals(-1L, run(chunker, speech(9.0) + pause(1000)))
        ready = true
        assertEquals(12_300L, run(chunker, speech(2.0) + pause(1000)))
    }

    @Test fun onlyTheEndOfALivePauseIsRepeatedAndItCountsTowardsTheHostLimit() {
        val chunker = live()
        run(chunker, speech(8.0) + pause(2000))
        assertEquals(SAMPLE_RATE * 300 / 1000, chunker.reset())
        // The repeated 300 ms is part of the 28 s that fit one request.
        assertEquals(28_000L, run(chunker, speech(40.0)))
        assertEquals("a cut inside speech repeats nothing", 0, chunker.reset())

        val normal = Chunker()
        run(normal, speech(21.0) + pause(1000))
        assertEquals(0, normal.reset())
    }

    @Test fun liveJudgesTheSameWindowsAsTheVoiceCheckWhateverTheReadSize() {
        val random = kotlin.random.Random(5)
        val samples = ShortArray(SAMPLE_RATE * 9) { i ->
            val loud = i / (SAMPLE_RATE / 4) % 5 != 0
            random.nextInt(if (loud) -6000 else -60, if (loud) 6000 else 60).toShort()
        }
        val phrase = LivePhrase { true }
        var at = 0
        while (at < samples.size) {
            val count = minOf(random.nextInt(1, frame + 1), samples.size - at)
            phrase.push(samples.copyOfRange(at, at + count), count)
            at += count
        }
        val pcm = java.nio.ByteBuffer.allocate(samples.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        samples.forEach(pcm::putShort)
        assertEquals(RelayVoice.measure(WaveFile.header(samples.size * 2L) + pcm.array()), phrase.voice())
    }

    @Test fun onlyAnEndingWithTooLittleVoiceNeedsThePhraseBeforeIt() {
        fun ending(frames: Sequence<ShortArray>) = LivePhrase { true }.apply { frames.forEach { push(it, it.size) } }.tooShortAlone
        assertTrue("a closing thank-you", ending(pause(300) + speech(0.7) + pause(300)))
        assertTrue("a word under 200 ms", ending(pause(300) + speech(0.14) + pause(300)))
        assertTrue("a soft word", ending(pause(300) + level(-41.0, 0.5) + pause(300)))
        assertTrue("speech without any quiet audio", ending(speech(6.0)))
        assertFalse("silence", ending(pause(2000)))
        assertFalse("the tap that stops the recording", ending(pause(1000) + speech(0.04)))
        assertFalse("a whole phrase", ending(pause(300) + speech(2.0) + pause(300)))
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

    @Test fun aJoinedEndingReplacesTheTextBeforeItAndNeverLosesIt() {
        fun ledger() = ChunkLedger().apply {
            repeat(3) { add(ChunkSpan(it, it * 9_000L, (it + 1) * 9_000L)) }
            done(0, "One.")
            done(1, "Send it by Friday")
        }
        val joined = ledger().apply { done(2, "Send it by Friday. Thank you.", joinsPrevious = true) }
        assertTrue(joined.complete)
        assertEquals("One. Send it by Friday. Thank you.", joined.text())

        val blank = ledger().apply { done(2, " ", joinsPrevious = true) }
        assertEquals("One. Send it by Friday", blank.text())

        val failed = ledger().apply { failed(2, RelayFailure.TIMEOUT, joinsPrevious = true) }
        assertEquals("One. Send it by Friday", failed.text())
        assertEquals(listOf(2), failed.gaps().map { it.first.index })

        // The chunk before it had failed or was never sent: the joined request stands in for it.
        val recovered = ChunkLedger().apply {
            repeat(2) { add(ChunkSpan(it, it * 9_000L, (it + 1) * 9_000L)) }
            failed(0, RelayFailure.NETWORK)
            done(1, "All of it.", joinsPrevious = true)
        }
        assertEquals("All of it.", recovered.text())
        assertTrue(recovered.gaps().isEmpty())
        val neither = ChunkLedger().apply {
            repeat(2) { add(ChunkSpan(it, it * 9_000L, (it + 1) * 9_000L)) }
            failed(1, RelayFailure.NETWORK, joinsPrevious = true)
        }
        assertTrue(neither.complete)
        assertEquals(listOf(0, 1), neither.gaps().map { it.first.index })
    }
}
