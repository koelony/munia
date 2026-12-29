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
    private fun live(ready: () -> Boolean = { true }) = Chunker(live = LivePhrase(ready = ready))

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

    private fun hold(most: Int = 90, ready: () -> Boolean = { true }) =
        Chunker(live = LivePhrase(joinsEndings = false, Settling(most = most, ready = ready)) { false })

    /** Feeds frames as the recorder does. Returns where each chunk begins and ends in the recording, in ms. */
    private fun chunks(chunker: Chunker, frames: Sequence<ShortArray>): List<Pair<Int, Int>> {
        val found = mutableListOf<Pair<Int, Int>>()
        var at = 0
        var samples = 0
        for (buffer in frames) {
            at += 20
            if (chunker.live!!.resting) {
                samples = chunker.rest(buffer, buffer.size)
            } else {
                samples += buffer.size
                if (chunker.feed(buffer, buffer.size)) {
                    found += at - samples * 1000 / SAMPLE_RATE to at
                    samples = chunker.reset()
                }
            }
        }
        if (!chunker.live!!.resting) found += at - samples * 1000 / SAMPLE_RATE to at
        return found
    }

    @Test fun aLongerPauseSettlesWhatWasSaid() {
        val audio = pause(300) + speech(2.0) + pause(2500) + speech(3.0) + pause(2200) + speech(1.0)
        // Each chunk ends about two seconds into the pause and begins some 300 ms before the voice comes back.
        val (first, second, third) = chunks(hold(), audio)
        assertEquals(0 to 4_260, first)
        assertEquals(9_760, second.second)
        assertTrue("$second", second.first in 4_300..4_500)
        assertTrue("$third", third.first in 8_800..9_800 && third.second == 11_000)
    }

    @Test fun aBreathOrAFewWordsDoNotSettle() {
        assertEquals("pauses under two seconds", 1, chunks(hold(), speech(2.0) + pause(1940) + speech(3.0) + pause(600)).size)
        // One second of words is not enough, but it counts together with what follows.
        assertEquals(listOf(0 to 7_160), chunks(hold(), pause(200) + speech(1.0) + pause(3000) + speech(1.0) + pause(2000)))
    }

    @Test fun silenceAfterASettledPartBelongsToNoChunk() {
        val (first, second) = chunks(hold(), pause(200) + speech(2.0) + pause(120_000) + speech(1.0) + pause(400))
        assertEquals(0 to 4_160, first)
        assertTrue("$second", second.first in 121_700..122_200)
        assertEquals("nothing follows", 1, chunks(hold(), pause(200) + speech(2.0) + pause(60_000)).size)
        assertEquals("a click is no speech", 1, chunks(hold(), pause(200) + speech(2.0) + pause(3000) + speech(0.04) + pause(3000)).size)
    }

    @Test fun aSofterVoiceAfterASettledPartIsHeardToo() {
        // The room is at -50 dBFS, the first sentence at -18 and the next one 25 dB softer.
        val room = level(-50.0, 2.6).toList().asSequence()
        val (first, second) = chunks(hold(), room + speech(2.0) + room + room + level(-43.0, 1.0) + room)
        assertTrue("$first", first.second < 7_200)
        assertTrue("$second", second.first in 8_800..9_800 && second.second == 13_400)
        assertEquals("the room alone", 1, chunks(hold(), room + speech(2.0) + room + room + room).size)
    }

    @Test fun noiseDoesNotKeepAPauseFromSettling() {
        // Speech in a room that is louder than a normal pause.
        val room = level(-34.0, 2.6).toList().asSequence()
        val talk = (0 until 150).flatMap { level(if (it % 5 == 0) -30.0 else -15.0, .02) }.asSequence()
        assertEquals(2, chunks(hold(), room + talk + room + talk).size)
        fun click() = pause(300) + speech(2.0) + pause(1000) + speech(0.04) + pause(1200)
        assertEquals("a click during the pause", 1, chunks(hold(), click()).size)
        assertTrue(chunks(hold(), click()).single().second < 4_500)
        // The next word has just begun, and it stays whole.
        assertEquals(1, chunks(hold(), pause(300) + speech(2.0) + pause(1940) + speech(1.0)).size)
    }

    @Test fun noSpeechIsLostBetweenChunks() {
        val random = kotlin.random.Random(9)
        repeat(20) {
            var frames = pause(200)
            val spoken = mutableListOf<IntRange>()
            var at = 200
            repeat(12) {
                val voice = random.nextInt(10, 400) * 20
                val quiet = random.nextInt(3, 200) * 20
                spoken += at until at + voice
                frames += speech(voice / 1000.0) + pause(quiet)
                at += voice + quiet
            }
            val chunks = chunks(hold(), frames)
            for (range in spoken) assertTrue("$range in $chunks", range.step(20).all { ms -> chunks.any { ms >= it.first && ms < it.second } })
            assertTrue("no chunk outgrows a request", chunks.all { it.second - it.first <= 28_000 })
        }
    }

    @Test fun settlingEndsWhenTheServiceHasEnoughParts() {
        val phrases = (1..30).flatMap { speech(2.0) + pause(2500) }.asSequence()
        assertEquals(30, chunks(hold(), pause(200) + phrases).size)
        val bounded = chunks(hold(most = 5), pause(200) + phrases)
        assertEquals(5, bounded.take(5).count { it.second - it.first < 5_000 })
        assertTrue("$bounded", bounded.size in 8..10)
        assertEquals("only while the host is ready", 0, chunks(hold { false }, pause(200) + speech(2.0) + pause(5000)).count { it.second < 7_200 })
    }

    @Test fun joinsPhrasesTheWayTheyRead() {
        fun join(vararg parts: String) = joinPhrases(parts.toList())
        assertEquals("聽日三點開會，你記得帶部電腦。如果遲到就打電話話我知", join("聽日三點開會", "你記得帶部電腦。", "如果遲到就打電話話我知"))
        assertEquals("個meeting改咗去Friday？記得update個calendar，唔該晒", join("個meeting改咗去Friday？", "記得update個calendar", "唔該晒"))
        assertEquals("我哋要趕deadline，所以要OT", join("我哋要趕deadline", "所以要OT"))
        assertEquals("I think we should. Move the meeting to Friday", join("I think we should", "Move the meeting to Friday"))
        assertEquals("I will be late, please start without me", join("I will be late", "please start without me"))
        assertEquals("And she agreed. To share the budget", join("And she agreed。", "to share the budget"))
        assertEquals("Yes. iPhone is fine", join("Yes.", "iPhone is fine"))
        assertEquals("nothing twice", "好，跟住", join("好，", "，跟住"))
        assertEquals("好", join("", "好", " ", "。"))
        assertEquals("It costs 5%, not more", join("It costs 5%", "not more"))
        // What follows never changes what is there.
        val parts = listOf("Fine", "then。", "we go", "去食飯", "OK?", "好")
        for (n in 1 until parts.size) assertTrue(joinPhrases(parts.take(n + 1)).startsWith(joinPhrases(parts.take(n))))
    }

    @Test fun theLastPartGetsTheFullStopThatRecognitionLeftOut() {
        assertEquals("佢煲咗湯，你記得早啲到。", withLastStop("佢煲咗湯，你記得早啲到"))
        assertEquals("我訂咗枱，今晚七點。", withLastStop("我訂咗枱，今晚七點 "))
        assertEquals("It works. Ship it.", withLastStop("It works. Ship it"))
        assertEquals("記得update個calendar。", withLastStop("記得update個calendar"))
        assertEquals("nothing follows the comma", "I will be late, Peter is away.", withLastStop("I will be late, Peter is away,"))
        assertEquals("佢話聽日嚟。", withLastStop("佢話聽日嚟，"))
        assertEquals("你收工未", withLastStop("你收工未，"))
        for (closed in listOf("", "好呀。", "Really?", "「好」", "得！")) assertEquals(closed, withLastStop(closed))
        for (question in listOf("我好攰，你可唔可以幫我將份文件send畀佢", "聽日開會，你嚟唔嚟", "到咗，你喺邊", "你收工未", "佢點解唔嚟",
            "I am here. Where are you", "You left. are you coming")) assertEquals(question, withLastStop(question))
        assertEquals("a question before it changes nothing", "你想食咩？我買外賣返嚟。", withLastStop("你想食咩？我買外賣返嚟"))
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
