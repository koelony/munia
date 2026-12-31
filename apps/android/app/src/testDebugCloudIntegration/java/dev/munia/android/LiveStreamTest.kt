package dev.munia.android

import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Plan `hold-to-talk`: one hold on a live connection, and what happens when the connection fails it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class LiveStreamTest {
    @get:Rule val folder = TemporaryFolder()
    private val main = LinkedBlockingQueue<() -> Unit>()
    private var time = 0L
    private val timers = mutableListOf<Pair<Long, () -> Unit>>()
    private val sent = LinkedBlockingQueue<Any>()
    private val drafts = mutableListOf<String>()
    private val whole = mutableListOf<CapturedChunk>()
    private val heard = mutableListOf<RelayEvent>()
    private val receipts = HostedDictationReceipts { 0 }
    private var selected = true
    private var ordinary: (CapturedChunk) -> RelayEvent = { RelayEvent.Transcript("whole ${it.index}", "hosted") }
    @Volatile private var opened: LiveLinkEvents? = null
    @Volatile private var closes = 0

    private val link = object : LiveLink {
        override fun text(message: String) { sent += message }
        override fun audio(frame: ByteArray) { sent += frame }
        override fun close() { closes++ }
    }

    private fun stream(words: String? = null, open: LiveOpener = { opened = it; link }) = LiveStream(
        open, { words }, { main += it },
        { wait, action -> (time + wait to action).let { timers += it; { timers -= it } } },
        { time }, { index, text, _ -> drafts += "$index $text" }, receipts, { selected },
        { piece, onEvent -> whole += piece; onEvent(ordinary(piece)); {} },
    )

    private fun run(what: String, done: () -> Boolean) {
        val limit = System.nanoTime() + 5_000_000_000
        while (true) {
            while (true) (main.poll() ?: break)()
            if (done()) return
            check(System.nanoTime() < limit) { "No sign of $what" }
            Thread.sleep(1)
        }
    }

    private fun pass(milliseconds: Long) {
        time += milliseconds
        timers.filter { it.first <= time }.forEach { timers -= it; it.second() }
    }

    private fun say(message: String) { checkNotNull(opened).message(message) }
    private fun ready() {
        checkNotNull(opened).connected()
        say("""{"t":"ready"}""")
    }
    private fun final(chunk: Int, text: String, receipt: String? = null) =
        say(JSONObject().put("t", "final").put("chunk", chunk).put("text", text).putOpt("receipt", receipt).toString())

    private fun speech(milliseconds: Int) = ShortArray(milliseconds * 16) { if (it / 320 % 5 == 0) 0 else if (it % 2 == 0) 8000 else -8000 }

    private fun piece(index: Int, samples: ShortArray = speech(1000), last: Boolean = false): CapturedChunk {
        val file = File(folder.root, "$index.wav")
        file.writeBytes(OpenAudio(index, samples, DoubleArray(0)).wave)
        return CapturedChunk(index, file, 0, samples.size / 16L, last = last)
    }

    private fun LiveStream.speak(samples: ShortArray) = samples.toList().chunked(320).forEach { samples(it.toShortArray(), it.size) }
    private fun LiveStream.finish(piece: CapturedChunk) = finish(piece) { heard += it }

    @Test fun keepsWhatIsSaidBeforeTheConnectionIsOpen() {
        val gate = LinkedBlockingQueue<Unit>()
        val stream = stream("""{"words":[{"word":"Claude"}]}""") { opened = it; gate.take(); link }
        stream.start()
        val spoken = speech(500)
        stream.speak(spoken)
        stream.cut()
        stream.end()
        assertTrue(sent.isEmpty())
        gate.put(Unit)
        run("the last message") { sent.size == 6 }
        val messages = sent.toList()
        assertEquals("""{"t":"start","words":[{"word":"Claude"}]}""", messages[0])
        assertEquals(listOf(6400, 6400, 3200), messages.subList(1, 4).map { (it as ByteArray).size })
        val pcm = messages.subList(1, 4).map { it as ByteArray }.reduce(ByteArray::plus)
        assertArrayEquals("the file holds the same", piece(0, spoken).file.readBytes().drop(WAVE_HEADER_BYTES).toByteArray(), pcm)
        assertEquals(listOf("""{"t":"cut"}""", """{"t":"end"}"""), messages.subList(4, 6))
    }

    @Test fun sendsLargerPiecesAfterTheFirstSecond() {
        val stream = stream()
        stream.start()
        run("the connection") { opened != null }
        val spoken = speech(2500)
        stream.speak(spoken)
        stream.cut()
        run("the last message") { sent.lastOrNull() == """{"t":"cut"}""" }
        val audio = sent.toList().filterIsInstance<ByteArray>()
        assertEquals(List(5) { 6400 } + List(3) { 12_800 } + 9600, audio.map { it.size })
        assertArrayEquals(piece(0, spoken).file.readBytes().drop(WAVE_HEADER_BYTES).toByteArray(), audio.reduce(ByteArray::plus))
    }

    @Test fun showsDraftsAndDeliversEachFinalOnce() {
        val stream = stream()
        stream.start()
        run("the connection") { opened != null }
        ready()
        say("""{"t":"draft","chunk":0,"text":"Hello","model_ms":90}""")
        run("the draft") { drafts.isNotEmpty() }
        assertTrue(stream.streaming)
        val receipt = "9000000000.${"a".repeat(64)}"
        // The final can be here before the recorder has closed the file.
        final(0, "Hello there.", receipt)
        run("the final") { main.isEmpty() }
        assertTrue(heard.isEmpty())
        stream.finish(piece(0))
        run("the words") { heard.isNotEmpty() }
        assertEquals(listOf(RelayEvent.Transcript("Hello there.", "hosted")), heard)
        assertEquals("12:$receipt", receipts.forText("Hello there."))
        assertTrue("no second request", whole.isEmpty())
        say("""{"t":"done"}""")
        run("the end") { closes == 1 }
        stream.close()
        assertEquals(1, closes)
    }

    @Test fun aLongSilenceKeepsTheConnectionWithoutAudio() {
        val stream = stream()
        stream.start()
        run("the connection") { opened != null }
        ready()
        stream.speak(speech(400))
        stream.cut()
        stream.quiet()
        run("the message") { sent.size == 4 }
        assertEquals("""{"t":"ping"}""", sent.last())
        say("""{"t":"pong"}""")
        run("nothing") { main.isEmpty() }
        assertTrue(stream.streaming)
    }

    @Test fun aChunkTheServiceCouldNotFinishGoesOutWhole() {
        val stream = stream()
        stream.start()
        run("the connection") { opened != null }
        ready()
        stream.finish(piece(0))
        say("""{"t":"failed","chunk":0,"error":"busy"}""")
        run("the words") { heard.size == 1 }
        stream.finish(piece(1, last = true))
        final(1, "live 1")
        run("the next words") { heard.size == 2 }
        assertEquals(listOf("whole 0", "live 1"), heard.map { (it as RelayEvent.Transcript).text })
        assertTrue("the rest stays live", stream.streaming)
    }

    @Test fun aLostConnectionSendsTheRestWhole() {
        val stream = stream()
        stream.start()
        run("the connection") { opened != null }
        ready()
        stream.finish(piece(0))
        checkNotNull(opened).closed("lost")
        run("the words") { heard.size == 1 }
        assertFalse(stream.streaming)
        stream.speak(speech(400))
        stream.cut()
        assertTrue("nothing more is sent", sent.isEmpty())
        say("""{"t":"draft","chunk":1,"text":"late","model_ms":90}""")
        stream.finish(piece(1))
        run("the next words") { heard.size == 2 }
        assertEquals(listOf(0, 1), whole.map { it.index })
        assertTrue(drafts.isEmpty())
    }

    @Test fun doesNotWaitLongerThanAnOrdinaryRequestWouldTake() {
        val stream = stream()
        stream.start()
        run("the connection") { opened != null }
        stream.finish(piece(0))
        pass(1_000)
        ready()
        run("the connection") { stream.streaming }
        pass(4_000)
        run("the check of the audio") { main.isEmpty() }
        assertTrue("one second of audio may take 4.1 seconds", whole.isEmpty())
        pass(100)
        run("the words") { heard.size == 1 }
        final(0, "too late")
        run("nothing else") { main.isEmpty() }
        assertEquals(listOf(RelayEvent.Transcript("whole 0", "hosted")), heard)
        assertEquals("one slow chunk ends the connection", 1, closes)
    }

    @Test fun aConnectionThatIsNotOpenYetGetsASecondAndAHalf() {
        val stream = stream()
        stream.start()
        stream.finish(piece(0))
        pass(1_499)
        run("the check of the audio") { opened != null && main.isEmpty() }
        assertTrue(whole.isEmpty())
        pass(1)
        run("the words") { heard.size == 1 && whole.size == 1 }
    }

    @Test fun aServiceWithoutLiveTextChangesNothing() {
        val stream = stream { throw RelayException("unsupported") }
        stream.start()
        stream.speak(speech(1000))
        stream.cut()
        stream.finish(piece(0, last = true))
        run("the words") { heard.size == 1 }
        assertEquals(1, whole.size)
        stream.close()
        assertEquals("there was nothing to close", 0, closes)
    }

    @Test fun aCancelledHoldTellsTheServiceAndHearsNothingMore() {
        val stream = stream()
        stream.start()
        run("the connection") { opened != null }
        ready()
        stream.speak(speech(400))
        run("the audio") { sent.size == 2 }
        val cancel = stream.finish(piece(0))
        cancel()
        stream.close()
        assertEquals("""{"t":"cancel"}""", sent.last())
        assertEquals(1, closes)
        final(0, "unwanted")
        stream.speak(speech(400))
        run("nothing") { main.isEmpty() }
        assertTrue(heard.isEmpty() && whole.isEmpty())
        assertEquals(3, sent.size)
    }

    @Test fun theServiceDecidesWhetherThereWereWords() {
        val stream = stream()
        stream.start()
        run("the connection") { opened != null }
        ready()
        // Far too even for the loudness check, as speech in a loud room can be.
        val even = ShortArray(16_000) { if (it % 2 == 0) 800 else -800 }
        assertFalse(checkNotNull(RelayVoice.measure(piece(0, even).file.readBytes())).hasSpeech)
        stream.finish(piece(0, even))
        final(0, "Heard anyway.")
        run("the words") { heard.size == 1 }
        assertEquals(RelayEvent.Transcript("Heard anyway.", "hosted"), heard.single())
        stream.finish(piece(1, even))
        final(1, "")
        run("the verdict") { heard.size == 2 }
        assertEquals("the audio was sent, so this isn't NoSpeech", RelayEvent.Transcript("", "hosted"), heard.last())
        assertTrue(whole.isEmpty())
    }

    @Test fun nobodyIsToldThatNothingWasSentAfterAudioWentOut() {
        var answer: RelayEvent = RelayEvent.NoSpeech
        ordinary = { answer }
        val stream = stream()
        stream.start()
        run("the connection") { opened != null }
        // The service has the audio, although it never got to say that it is ready.
        checkNotNull(opened).connected()
        checkNotNull(opened).closed("lost")
        stream.finish(piece(0))
        run("the ordinary request") { heard.size == 1 }
        assertEquals(RelayEvent.Transcript("", "hosted"), heard.single())
        answer = RelayEvent.Transcript("Found.", "hosted")
        stream.finish(piece(1))
        run("the next request") { heard.size == 2 }
        assertEquals(answer, heard.last())

        answer = RelayEvent.NoSpeech
        val refused = stream { throw RelayException("unsupported") }
        refused.start()
        refused.finish(piece(2))
        run("the last request") { heard.size == 3 }
        assertEquals("this service got no audio", RelayEvent.NoSpeech, heard.last())
    }

    @Test fun aMutedMicrophoneNeedsNoAnswerAndAnotherAccountGetsNone() {
        val stream = stream()
        stream.start()
        run("the connection") { opened != null }
        ready()
        stream.finish(piece(0, ShortArray(16_000)))
        run("the verdict") { heard.size == 1 }
        assertEquals("the silence was sent", RelayEvent.Transcript("", "hosted"), heard.single())
        selected = false
        final(1, "for someone else")
        stream.finish(piece(1))
        run("the ordinary request, which fails for its own reason") { whole.size == 1 }
    }
}
