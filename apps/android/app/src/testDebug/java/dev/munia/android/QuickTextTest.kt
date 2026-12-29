package dev.munia.android

import android.text.Spanned
import android.text.style.UnderlineSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Plan `hold-to-talk`: when quick requests go out, and which answers show. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QuickTextTest {
    private var time = 10_000L
    private var timer: Pair<Long, () -> Unit>? = null
    private var chunk = 0
    /** Milliseconds of speech in the open chunk; the rest of it is silence. */
    private var voice = 0
    private var audio = 0
    private var ready = true
    private val asked = mutableListOf<Pair<OpenAudio, (RelayEvent) -> Unit>>()
    private val shown = mutableListOf<String>()
    private var dropped = 0

    private fun open(): OpenAudio {
        val silence = (audio - voice) / RelayVoice.WINDOW_MS
        // Speech has short quiet moments, which the voice check needs as its noise floor.
        val levels = DoubleArray(audio / RelayVoice.WINDOW_MS) { if (it < silence || it % 5 == 0) -80.0 else -20.0 }
        return OpenAudio(chunk, ShortArray(audio * SAMPLE_RATE / 1000), levels)
    }

    private fun quick(hosted: Boolean = false, metered: Boolean = false) = QuickText(
        { time }, { delay, action -> timer = time + delay to action; { timer = null } }, { it(open()) },
        if (hosted) null else { audio, onEvent -> asked += audio to onEvent; { dropped++ } },
        { ready }, QuickTextPace(metered),
    ) { shown += it.text }

    /** Speaks on without a break. The first 400 ms of a chunk stay quiet. */
    private fun speak(milliseconds: Int) {
        val until = time + milliseconds
        while (time < until) {
            time += 20
            audio += 20
            if (audio > 400) voice += 20
            timer?.takeIf { it.first <= time }?.let { timer = null; it.second() }
        }
    }

    private fun answer(text: String, path: String = "direct", request: Int = asked.lastIndex) =
        asked[request].second(RelayEvent.Transcript(text, path))

    @Test fun asksOnceThereIsAWordAndThenOnlyOneAtATime() {
        quick().start()
        speak(600)
        assertEquals(0, asked.size)
        speak(400)
        assertEquals(1, asked.size)
        speak(3_000)
        assertEquals("the first request is still running", 1, asked.size)
        answer("今日")
        assertEquals(listOf("今日"), shown)
        speak(200)
        assertEquals("a slow answer earns no extra wait beyond its share", 1, asked.size)
        speak(3_200)
        assertEquals(2, asked.size)
        assertTrue("the whole chunk goes again", asked[1].first.milliseconds > 6_000)
    }

    @Test fun keepsAReadableRhythmWhenTheHostIsFast() {
        quick().start()
        val sentAt = mutableListOf<Long>()
        repeat(500) {
            speak(20)
            if (asked.size > sentAt.size) {
                sentAt += time
                answer("字".repeat(asked.size))
            }
        }
        val gaps = sentAt.zipWithNext { a, b -> b - a }
        assertTrue("$gaps", gaps.all { it in 500L..760L })
        assertTrue("${asked.size} requests in 10 s", asked.size in 14..20)
    }

    @Test fun silenceAsksNothingNew() {
        quick().start()
        speak(1_200)
        answer("你好")
        val before = asked.size
        repeat(100) { // Two seconds without a new word.
            time += 20
            audio += 20
            timer?.takeIf { it.first <= time }?.let { timer = null; it.second() }
        }
        // The trailing windows of this fake are always voice, so only the count of new voice may allow one more.
        assertTrue(asked.size <= before + 4)
    }

    @Test fun meteredAndRelayedConnectionsRepeatLessAudio() {
        fun audioSentIn(seconds: Int, path: String, metered: Boolean): Long {
            asked.clear(); audio = 0; voice = 0; chunk++
            val quick = quick(metered = metered)
            quick.start()
            var count = 0
            repeat(seconds * 50) {
                speak(20)
                if (asked.size > count) { count = asked.size; answer("a".repeat(count), path) }
            }
            quick.cancel()
            return quick.sentAudioMs
        }
        val free = audioSentIn(12, "direct", metered = false)
        val relayed = audioSentIn(12, "relay", metered = false)
        val metered = audioSentIn(12, "direct", metered = true)
        assertTrue("direct $free, relayed $relayed, metered $metered", relayed < free / 2 && metered <= relayed)
        assertTrue("about four times the speech, not $metered", metered <= 9 * 12_000 / 2)
    }

    @Test fun aFinishedChunkOutranksItsDraftsAndLateOnesAreIgnored() {
        val quick = quick()
        quick.start()
        speak(1_200)
        quick.heard(0, "今日天氣好好。")
        answer("今日天")
        assertEquals("a late draft changes nothing", listOf("今日天氣好好。"), shown)
        chunk = 1; audio = 0; voice = 0
        speak(3_000)
        answer("聽日呢。")
        assertEquals("今日天氣好好。聽日呢", quick.text)
        assertEquals("a draft's own full stop would flicker", "今日天氣好好。聽日呢", shown.last())
    }

    @Test fun anEmptyDraftKeepsTheWordsThatWereThere() {
        quick().start()
        speak(1_200)
        answer("你好")
        speak(1_500)
        answer("")
        assertEquals(listOf("你好"), shown)
    }

    @Test fun aFinishedChunkWithoutSpeechTakesAnInventedDraftBack() {
        val quick = quick()
        quick.start()
        speak(1_200)
        answer("多謝")
        quick.stop()
        quick.heard(0, "")
        assertEquals(listOf("多謝", ""), shown)
    }

    @Test fun waitsWhileAChunkIsDueOrTheFingerMoves() {
        ready = false
        quick().start()
        speak(2_000)
        assertEquals(0, asked.size)
        ready = true
        speak(200)
        assertEquals(1, asked.size)
    }

    @Test fun nothingShowsAfterCancel() {
        val quick = quick()
        quick.start()
        speak(1_200)
        quick.cancel()
        assertEquals(1, dropped)
        answer("唔好出現")
        quick.heard(0, "唔好出現")
        speak(3_000)
        assertEquals(emptyList<String>(), shown)
        assertEquals(1, asked.size)
    }

    @Test fun failuresBackOffAndThenStop() {
        quick().start()
        speak(1_200)
        asked.last().second(RelayEvent.Failed(RelayFailure.HOST_FAILED))
        speak(1_000)
        assertEquals("waits two seconds", 1, asked.size)
        speak(1_400)
        assertEquals(2, asked.size)
        asked.last().second(RelayEvent.Failed(RelayFailure.HOST_FAILED))
        speak(5_000)
        assertEquals(3, asked.size)
        asked.last().second(RelayEvent.Failed(RelayFailure.HOST_FAILED))
        speak(20_000)
        assertEquals("three in a row are enough", 3, asked.size)
    }

    @Test fun koelonyCloudNeverGetsTheSameSpeechTwice() {
        val quick = quick(hosted = true)
        quick.start()
        speak(10_000)
        assertEquals(0, asked.size)
        quick.heard(0, "第一句。")
        quick.heard(1, "Second one.")
        assertEquals(listOf("第一句。", "第一句。Second one."), shown)
    }

    @Test fun wordsAreSettledOnceTheirChunkAndTheOnesBeforeItAreFinished() {
        val quick = quick(hosted = true)
        quick.start()
        quick.drafted(0, "你好嗎", 200)
        assertEquals(LiveWords("你好嗎", 0), quick.words)
        quick.drafted(1, "食咗飯", 200)
        quick.heard(1, "食咗飯")
        assertEquals("an earlier part is still open", LiveWords("你好嗎，食咗飯", 0), quick.words)
        quick.heard(0, "你好嗎？")
        assertEquals(LiveWords("你好嗎？食咗飯"), quick.words)
        quick.drafted(2, "出街", 200)
        assertEquals(LiveWords("你好嗎？食咗飯，出街", 7), quick.words)
        quick.heard(2, "出街")
        quick.complete()
        assertEquals("nobody adds the last full stop after this", LiveWords("你好嗎？食咗飯，出街。"), quick.words)
    }

    @Test fun draftsNobodyAskedForShowUntilTheirChunkIsFinished() {
        val quick = quick(hosted = true)
        quick.start()
        quick.drafted(0, "你好。", 200)
        assertFalse(quick.prefersPhrases)
        quick.heard(0, "你好嗎？")
        quick.drafted(0, "你好", 200)
        quick.drafted(1, "Fine", 900)
        assertTrue("a long chunk takes too long to repeat", quick.prefersPhrases)
        quick.cancel()
        quick.drafted(1, "Fine thanks", 200)
        assertEquals(listOf("你好", "你好嗎？", "你好嗎？Fine"), shown)
        assertEquals(0, asked.size)
    }

    @Test fun thePreviewShowsTheEndOfTheText() {
        assertEquals("短", quickTail("短"))
        assertEquals("…defgh", quickTail("abcdefgh", 5))
        assertEquals("never half an emoji", "…ab", quickTail("x😀ab", 3))
    }

    @Test fun theCardUnderlinesWhatCanStillChange() {
        fun card(text: String, settled: Int, inField: Boolean): Pair<String, List<String>> {
            val shown = cardText(LiveWords(text, settled), inField)
            val lines = (shown as? Spanned)?.getSpans(0, shown.length, UnderlineSpan::class.java).orEmpty()
            return shown.toString() to lines.map { shown.substring((shown as Spanned).getSpanStart(it), shown.getSpanEnd(it)) }
        }
        assertEquals("only the open words, without the comma before them", "出街" to listOf("出街"), card("你好嗎，出街", 3, inField = true))
        assertEquals("nothing is open", "" to emptyList<String>(), card("你好嗎？", 4, inField = true))
        assertEquals("你好嗎，出街" to listOf("，出街"), card("你好嗎，出街", 3, inField = false))
        assertEquals("你好嗎？" to emptyList<String>(), card("你好嗎？", 4, inField = false))
        val (long, line) = card("a".repeat(30) + "b".repeat(70), 30, inField = false)
        assertEquals("…" + "b".repeat(60), long)
        assertEquals(listOf(long), line)
    }

    @Test fun theOpenChunkIsAWaveTheHostAccepts() {
        val samples = ShortArray(SAMPLE_RATE) { if (it < 8_000) 0 else (if (it % 2 == 0) 6_000 else -6_000).toShort() }
        val levels = DoubleArray(50) { if (it < 25) -100.0 else -14.7 }
        val open = OpenAudio(0, samples, levels)
        val voice = checkNotNull(RelayVoice.measure(open.wave))
        assertEquals(1_000, voice.durationMs)
        assertTrue(voice.hasSpeech)
        assertEquals(500, open.voicedMs())
        assertEquals(200, open.voicedMs(after = 800))
    }
}
