package dev.munia.android

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeechCheckTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val pcm = checkNotNull(javaClass.getResourceAsStream("/relay-short-cantonese.pcm")).use { it.readBytes() }
    private fun wave(pcm: ByteArray) = WaveFile.header(pcm.size.toLong()) + pcm
    private fun hiss(level: Int) = ByteBuffer.allocate(2 * SAMPLE_RATE * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
        val random = Random(4)
        // Louder in the middle, so the loudness check takes it for speech.
        for (index in 0 until 2 * SAMPLE_RATE) putShort(random.nextInt(-1, 2).let { it * if (index in 10_000..20_000) level else 1 }.toShort())
    }.array()
    private fun voice(wave: ByteArray) = checkNotNull(RelayVoice.measure(wave))

    @Test fun theAppCarriesTheDetectorAndItDecides() {
        val speech = wave(pcm)
        val heard = SpeechCheck.check(context, speech, voice(speech))
        assertTrue(heard.speech)
        assertNotNull(heard.heard)
        val hiss = wave(hiss(3000))
        assertTrue(voice(hiss).hasSpeech)
        assertFalse(SpeechCheck.check(context, hiss, voice(hiss)).speech)
    }

    @Test fun anyFailureLeavesTheDecisionToLoudness() {
        val speech = wave(pcm)
        val silence = wave(ByteArray(BYTES_PER_SECOND))
        for (failure in listOf(java.io.FileNotFoundException(), IllegalArgumentException(), OutOfMemoryError())) {
            val sent = SpeechCheck.decide(speech, voice(speech)) { throw failure }
            assertTrue(sent.speech)
            assertNull(sent.heard)
            assertFalse(SpeechCheck.decide(silence, voice(silence)) { throw failure }.speech)
        }
        // The next recording can use the detector again.
        assertNotNull(SpeechCheck.check(context, speech, voice(speech)).heard)
    }

    private fun take(vararg answers: RelayEvent): RelayDictation {
        var committed = 0
        lateinit var take: RelayDictation
        val listener = object : RelayDictation.Listener {
            override fun connectionPending(waiting: Boolean) {}
            override fun progress(done: Int, pending: Int) {}
            override fun commit(text: String, gaps: List<Pair<ChunkSpan, RelayFailure>>) { committed++ }
        }
        val left = ArrayDeque(answers.toList())
        take = RelayDictation(context, RelayDevice("127.0.0.1:9000", "01".repeat(32), "Test"), listener, upload = { _, onEvent ->
            onEvent(left.removeFirst())
            val cancel: () -> Unit = {}
            cancel
        })
        answers.indices.forEach { take.chunk(CapturedChunk(it, java.io.File.createTempFile("chunk", ".wav", context.cacheDir), it * 1000L, it * 1000L + 1000)) }
        assertFalse(take.nothingSent)
        take.recordingEnded()
        assertEquals(1, committed)
        return take
    }

    @Test fun onlyARecordingWithoutAnySpeechCountsAsNotSent() {
        assertTrue(take(RelayEvent.NoSpeech).nothingSent)
        assertTrue(take(RelayEvent.NoSpeech, RelayEvent.NoSpeech).nothingSent)
        assertFalse(take(RelayEvent.NoSpeech, RelayEvent.Transcript("", "hosted")).nothingSent)
        assertFalse(take(RelayEvent.Transcript("words", "hosted"), RelayEvent.NoSpeech).nothingSent)
        assertFalse(take(RelayEvent.Failed(RelayFailure.TIMEOUT)).nothingSent)
    }
}
