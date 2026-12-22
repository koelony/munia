package dev.munia.android

import android.os.Looper
import android.os.storage.StorageManager
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import kotlin.math.PI
import kotlin.math.sin
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.shadows.ShadowStorageManager

/** Live dictation (plan `live-dictation`) from microphone samples to the committed text. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [LiveDictationTest.RoomyStorage::class])
class LiveDictationTest {
    /** Robolectric reports no free space, which would end the recording at the first cut. */
    @Implements(StorageManager::class)
    class RoomyStorage : ShadowStorageManager() {
        @Implementation fun getUuidForPath(path: File): UUID = StorageManager.UUID_DEFAULT
        @Implementation fun getAllocatableBytes(id: UUID): Long = 1L shl 30
    }

    private val context get() = RuntimeEnvironment.getApplication()
    private val paired = RelayDevice("127.0.0.1:9000", "01".repeat(32), "Test")

    @After fun tearDown() = ShadowAudioRecord.clearSource()

    private class Heard(val piece: CapturedChunk, val samples: ShortArray, val voice: RelayVoice)

    private class Host : RelayDictation.Listener {
        val committed = mutableListOf<String>()
        override fun connectionPending(waiting: Boolean) {}
        override fun progress(done: Int, pending: Int) {}
        override fun commit(text: String, gaps: List<Pair<ChunkSpan, RelayFailure>>) {
            assertTrue(gaps.isEmpty())
            committed += text
        }
    }

    private fun tone(ms: Int) = ShortArray(SAMPLE_RATE / 1000 * ms) { (6000 * sin(2 * PI * 220 * it / SAMPLE_RATE)).toInt().toShort() }
    private fun silence(ms: Int) = ShortArray(SAMPLE_RATE / 1000 * ms) { if (it % 2 == 0) 20 else -20 }

    /** Plays [audio] into the microphone and answers every chunk at once, or never when [answer] is false. */
    private fun record(audio: ShortArray, live: Boolean, answer: Boolean = true): Triple<List<Heard>, Host, RelayDictation> {
        val heard = mutableListOf<Heard>()
        val host = Host()
        val session = RelayDictation(context, paired, host, upload = { piece, onEvent ->
            val wave = piece.file.readBytes()
            val samples = ShortArray((wave.size - WAVE_HEADER_BYTES) / 2) {
                val at = WAVE_HEADER_BYTES + it * 2
                ((wave[at].toInt() and 0xff) or (wave[at + 1].toInt() shl 8)).toShort()
            }
            heard += Heard(piece, samples, checkNotNull(RelayVoice.measure(wave)))
            if (answer) onEvent(RelayEvent.Transcript("${piece.index}", "fixture"))
            val cancel: () -> Unit = {}
            cancel
        })
        val capture = Capture(context)
        var played = 0
        ShadowAudioRecord.setSourceProvider {
            object : ShadowAudioRecord.AudioRecordSource {
                override fun readInShortArray(data: ShortArray, offset: Int, size: Int, blocking: Boolean): Int {
                    // Deliver what was cut so far before more audio arrives, as a real-time recording does.
                    val count = minOf(size, audio.size - played)
                    if (count == 0) capture.stop() else audio.copyInto(data, offset, played, played + count)
                    played += count
                    Thread.sleep(0, 200_000)
                    return count
                }
            }
        }
        var result: Result<VoiceRecording>? = null
        capture.start(60, dictationChunker(live, paired, session), session::chunk, { _, _ -> }, {},
            preparedStorage = CompletableFuture.completedFuture(true)) {
            result = it
            session.recordingEnded()
        }
        val until = System.nanoTime() + 20_000_000_000L
        while (result == null && System.nanoTime() < until) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(1)
        }
        capture.close()
        assertEquals(audio.size, checkNotNull(result).getOrThrow().sampleCount)
        return Triple(heard, host, session)
    }

    private val twoPhrasesAndATail = tone(2500) + silence(700) + tone(2600) + silence(600) + tone(500)

    @Test fun phrasesAreSentWhileRecordingAndCommittedOnceInOrder() {
        val (heard, host) = record(twoPhrasesAndATail, live = true)
        assertEquals(3, heard.size)
        assertEquals(listOf("0 1 2"), host.committed)
        // Only the short tail is left to transcribe after the recording ends.
        assertTrue(heard.last().piece.run { endMs - startMs } <= 1_100)
    }

    @Test fun noSpeechIsLostOrRepeatedAcrossLiveCuts() {
        val (heard) = record(twoPhrasesAndATail, live = true)
        fun loud(samples: ShortArray) = samples.count { it > 100 || it < -100 }
        assertEquals(loud(twoPhrasesAndATail), heard.sumOf { loud(it.samples) })
        // Without the repeated pause the 500 ms tail would measure as noise and be dropped.
        heard.forEach { assertTrue("chunk ${it.piece.index}", it.voice.hasSpeech) }
        heard.zipWithNext { a, b -> assertEquals(300L, a.piece.endMs - b.piece.startMs) }
    }

    @Test fun offKeepsOneChunkWithTheRecordingUnchanged() {
        val (heard, host) = record(twoPhrasesAndATail, live = false)
        assertTrue(twoPhrasesAndATail.contentEquals(heard.single().samples))
        assertEquals(listOf("0"), host.committed)
    }

    @Test fun aSlowHostNeverGetsAQueueOfShortChunks() {
        val (heard, host, session) = record(twoPhrasesAndATail, live = true, answer = false)
        assertEquals("only the first phrase is sent", 1, heard.size)
        assertFalse(session.idle)
        assertTrue(host.committed.isEmpty())
        session.cancel()
    }

    @Test fun theSettingIsOffUntilTurnedOn() {
        assertFalse(VoicePreferences(context).liveDictation)
        VoicePreferences(context).liveDictation = true
        assertTrue(VoicePreferences(context).liveDictation)
    }
}
