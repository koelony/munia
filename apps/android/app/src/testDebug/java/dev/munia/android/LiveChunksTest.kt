package dev.munia.android

import android.os.Looper
import android.os.storage.StorageManager
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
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

/** Chunks that end at pauses (plan `hold-to-talk`), from microphone samples to the committed text. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, shadows = [LiveChunksTest.RoomyStorage::class])
class LiveChunksTest {
    /** Robolectric reports no free space, which would end the recording at the first cut. */
    @Implements(StorageManager::class)
    class RoomyStorage : ShadowStorageManager() {
        @Implementation fun getUuidForPath(path: File): UUID = StorageManager.UUID_DEFAULT
        @Implementation fun getAllocatableBytes(id: UUID): Long = freeBytes.also { onCheck() }

        companion object {
            const val PLENTY = 1L shl 30
            var freeBytes = PLENTY
            var onCheck = {}
        }
    }

    private val context get() = RuntimeEnvironment.getApplication()
    private val paired = RelayDevice("127.0.0.1:9000", "01".repeat(32), "Test")
    /** How far into the recording each storage check ran, in milliseconds. */
    private val storageChecks = mutableListOf<Long>()

    @After fun tearDown() {
        ShadowAudioRecord.clearSource()
        RoomyStorage.freeBytes = RoomyStorage.PLENTY
    }

    private class Heard(val piece: CapturedChunk, val samples: ShortArray, val voice: RelayVoice)

    private class Host : RelayDictation.Listener {
        val committed = mutableListOf<String>()
        val gaps = mutableListOf<Int>()
        var chunks = 0
        override fun connectionPending(waiting: Boolean) {}
        override fun progress(done: Int, pending: Int) {
            chunks = done + pending
        }
        override fun commit(text: String, gaps: List<Pair<ChunkSpan, RelayFailure>>) {
            committed += text
            this.gaps += gaps.map { it.first.index }
        }
    }

    private fun tone(ms: Int) = ShortArray(SAMPLE_RATE / 1000 * ms) { (6000 * sin(2 * PI * 220 * it / SAMPLE_RATE)).toInt().toShort() }
    private fun silence(ms: Int) = ShortArray(SAMPLE_RATE / 1000 * ms) { if (it % 2 == 0) 20 else -20 }

    /**
     * Plays [audio] into the microphone and answers every chunk at once, or never when [answer] is false.
     * [atEnd] runs after the last sample, just before the recording stops. [recorded] is how many samples
     * the recording must have: all of them, unless it ends by itself.
     */
    private fun record(
        audio: ShortArray, live: Boolean, answer: Boolean = true, recorded: Int = audio.size, tap: AudioTap? = null,
        atEnd: () -> Unit = {},
    ): Triple<List<Heard>, Host, RelayDictation> {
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
        RoomyStorage.onCheck = { storageChecks += played * 1000L / SAMPLE_RATE }
        ShadowAudioRecord.setSourceProvider {
            object : ShadowAudioRecord.AudioRecordSource {
                override fun readInShortArray(data: ShortArray, offset: Int, size: Int, blocking: Boolean): Int {
                    // Deliver what was cut so far before more audio arrives, as a real-time recording does.
                    val count = minOf(size, audio.size - played)
                    if (count == 0) {
                        atEnd()
                        capture.stop()
                    } else audio.copyInto(data, offset, played, played + count)
                    played += count
                    Thread.sleep(0, 200_000)
                    return count
                }
            }
        }
        var result: Result<VoiceRecording>? = null
        capture.start(RECORDING_LIMIT_SECONDS, if (live) Chunker(live = LivePhrase { session.idle }) else Chunker(), session::chunk, { _, _ -> }, {},
            preparedStorage = CompletableFuture.completedFuture(true), tap = tap) {
            result = it
            session.recordingEnded()
        }
        val until = System.nanoTime() + 20_000_000_000L
        while (result == null && System.nanoTime() < until) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(1)
        }
        capture.close()
        assertEquals(recorded, checkNotNull(result).getOrThrow().sampleCount)
        assertTrue(host.gaps.isEmpty())
        return Triple(heard, host, session)
    }

    /** Chunk files are deleted on another thread. */
    private fun waitForDeletions() {
        val done = CountDownLatch(1)
        RelayHealth.onMetadata(done::countDown)
        assertTrue(done.await(10, TimeUnit.SECONDS))
    }

    /** Nine seconds with pauses, long enough for a live chunk to end at the next pause. */
    private fun phrases() = tone(4000) + silence(500) + tone(4500)
    private val twoSectionsAndAPhrase = phrases() + silence(700) + phrases() + silence(600) + tone(2500)
    private val twoSectionsAndAWord = phrases() + silence(700) + phrases() + silence(900) + tone(600) + silence(200)
    private fun loud(samples: ShortArray) = samples.count { it > 100 || it < -100 }

    @Test fun phrasesAreSentWhileRecordingAndCommittedOnceInOrder() {
        val (heard, host) = record(twoSectionsAndAPhrase, live = true)
        assertEquals(3, heard.size)
        assertEquals(listOf("0 1 2"), host.committed)
        // Only the last phrase is left to transcribe after the recording ends.
        assertTrue(heard.last().piece.run { endMs - audioStartMs } <= 3_100)
    }

    @Test fun noSpeechIsLostOrRepeatedAcrossLiveCuts() {
        val (heard) = record(twoSectionsAndAPhrase, live = true)
        assertEquals(loud(twoSectionsAndAPhrase), heard.sumOf { loud(it.samples) })
        // The host never judges a live chunk by the rules it has for very little voice.
        heard.forEach { assertTrue("chunk ${it.piece.index}", it.voice.voicedMs >= 1500) }
        heard.zipWithNext { a, b -> assertEquals(300L, a.piece.endMs - b.piece.startMs) }
    }

    /** Koelony Cloud counts a chunk once, by its samples, whether they came live or as a file. */
    @Test fun whatIsSentLiveIsWhatTheFilesHold() {
        val chunks = mutableListOf(mutableListOf<Short>())
        var ends = 0
        val (heard) = record(twoSectionsAndAPhrase, live = true, tap = object : AudioTap {
            override fun samples(buffer: ShortArray, count: Int) { chunks.last() += buffer.take(count) }
            override fun cut() { chunks += mutableListOf<Short>() }
            override fun end() { ends++ }
        })
        assertEquals(1, ends)
        assertTrue("nothing follows the last cut", chunks.removeAt(chunks.lastIndex).isEmpty())
        assertEquals(heard.map { it.samples.toList() }, chunks)
        assertEquals(listOf(false, false, true), heard.map { it.piece.last })
    }

    @Test fun aShortEndingIsSentAgainWithThePhraseBeforeIt() {
        val audio = twoSectionsAndAWord
        val (heard, host) = record(audio, live = true)
        assertEquals(3, heard.size)
        val (_, before, ending) = heard
        assertTrue(ending.piece.joinsPrevious)
        assertEquals(before.piece.startMs, ending.piece.audioStartMs)
        // One unbroken stretch of the recording: nothing repeated or missing where they join.
        val from = (before.piece.startMs * SAMPLE_RATE / 1000).toInt()
        assertTrue(audio.copyOfRange(from, audio.size).contentEquals(ending.samples))
        assertEquals(listOf("0 2"), host.committed)
        waitForDeletions()
        assertEquals("the ending's first file is deleted too", 0, WaveFile.directory(context).list()?.size)
    }

    @Test fun aShortEndingIsSentAloneWhenTheJoinedFileCannotBeWritten() {
        val voice = WaveFile.directory(context)
        try {
            val (heard, host) = record(twoSectionsAndAWord, live = true, atEnd = {
                voice.setWritable(false)
                assumeFalse("root can still write here", voice.canWrite())
            })
            assertEquals(3, heard.size)
            assertFalse(heard.last().piece.joinsPrevious)
            assertEquals("no text is lost", listOf("0 1 2"), host.committed)
        } finally {
            voice.setWritable(true)
        }
    }

    @Test fun liveCutsCheckStorageAtMostEveryThirtySeconds() {
        val (heard) = record(twoSectionsAndAPhrase, live = true)
        assertTrue(heard.size > 1)
        assertEquals("checked before the recording, so not again within 22 seconds", emptyList<Long>(), storageChecks)
        // Without a pause, cuts come at the 28 s limit: 28, 56, 84 and 112 s.
        record(tone(113_000), live = true)
        assertEquals(listOf(56_000L, 112_000L), storageChecks)
    }

    @Test fun aFullDiskEndsTheRecordingAtTheNextCheckAndKeepsItsText() {
        RoomyStorage.freeBytes = 0
        // Cuts come at 28 and 56 s. Normal chunks check at the first one, live ones after 30 s.
        val (_, normal) = record(tone(60_000), live = false, recorded = 28 * SAMPLE_RATE)
        assertEquals(listOf("0"), normal.committed)
        val (_, live) = record(tone(60_000), live = true, recorded = 56 * SAMPLE_RATE)
        assertEquals(listOf("0 1"), live.committed)
    }

    @Test fun silenceAfterTheLastPhraseIsNotSentAgain() {
        val (heard) = record(phrases() + silence(2500), live = true)
        assertEquals(2, heard.size)
        assertFalse(heard.last().piece.joinsPrevious)
        assertFalse(heard.last().voice.hasSpeech)
    }

    @Test fun aShortEndingStaysAloneWhenBothWouldNotFitOneRequest() {
        // 27 s without a pause, then a word: together they exceed the 28 s limit.
        val (heard) = record(tone(500) + silence(500) + tone(26_000) + silence(1200) + tone(600), live = true)
        assertEquals(2, heard.size)
        assertFalse(heard.last().piece.joinsPrevious)
    }

    @Test fun offKeepsOneChunkWithTheRecordingUnchanged() {
        val audio = phrases() + silence(900) + tone(600)
        val (heard, host) = record(audio, live = false)
        assertTrue(audio.contentEquals(heard.single().samples))
        assertEquals(listOf("0"), host.committed)
    }

    @Test fun offCutsAfterTwentySecondsWithoutOverlapAndNeverJoins() {
        val audio = phrases() + phrases() + tone(2000) + silence(900) + tone(600) + silence(200)
        val (heard, host) = record(audio, live = false)
        assertEquals(2, heard.size)
        val (first, ending) = heard
        assertFalse(ending.piece.joinsPrevious)
        assertEquals(first.piece.endMs, ending.piece.startMs)
        assertTrue(audio.contentEquals(first.samples + ending.samples))
        assertEquals(listOf("0 1"), host.committed)
        assertEquals("storage is checked at every cut", listOf(first.piece.endMs), storageChecks)
    }

    @Test fun aSlowHostNeverGetsAQueueOfShortChunks() {
        val (heard, host, session) = record(twoSectionsAndAPhrase, live = true, answer = false)
        assertEquals("only the first section is sent", 1, heard.size)
        assertEquals("the rest waits as one chunk", 2, host.chunks)
        assertFalse(session.idle)
        assertTrue(host.committed.isEmpty())
        session.cancel()
    }

    /**
     * The host has chunk 0 when the recording ends with chunk 2, which also holds the unsent chunk 1.
     * Gives the host's [answers] in turn, and returns the chunks it was sent.
     */
    private fun joinedEnding(vararg answers: RelayEvent): Pair<Host, List<Int>> {
        val host = Host()
        val sent = mutableListOf<Pair<CapturedChunk, (RelayEvent) -> Unit>>()
        val session = RelayDictation(context, paired, host, upload = { piece, onEvent -> sent += piece to onEvent; {} })
        fun piece(index: Int, start: Long, end: Long, from: Long = start) =
            CapturedChunk(index, File.createTempFile("chunk", ".wav", context.cacheDir), start, end, from)
        session.chunk(piece(0, 0, 22_000))
        val unsent = piece(1, 22_000, 43_000)
        session.chunk(unsent)
        session.chunk(piece(2, 42_700, 44_000, from = 22_000))
        session.recordingEnded()
        waitForDeletions()
        assertFalse(unsent.file.exists())
        for (answer in answers) sent.last().second(answer)
        return host to sent.map { it.first.index }
    }

    @Test fun anUnsentChunkIsReplacedByTheJoinedEnding() {
        val (host, sent) = joinedEnding(
            RelayEvent.Transcript("First", "fixture"), RelayEvent.Transcript("second. Thanks.", "fixture"))
        assertEquals("the ending already holds chunk 1", listOf(0, 2), sent)
        assertEquals(listOf("First second. Thanks."), host.committed)
        assertTrue(host.gaps.isEmpty())
    }

    @Test fun aFailedJoinedEndingIsAGapForBothItsChunks() {
        val (host) = joinedEnding(RelayEvent.Transcript("First", "fixture"), RelayEvent.Failed(RelayFailure.TIMEOUT))
        assertEquals(listOf("First"), host.committed)
        assertEquals(listOf(1, 2), host.gaps)
    }

    @Test fun anExpiredQueueIsAGapForTheReplacedChunkToo() {
        val (host, sent) = joinedEnding(RelayEvent.Failed(RelayFailure.TIMEOUT, admissionExpired = true))
        assertEquals(listOf(0), sent)
        assertEquals(1, host.committed.size)
        assertEquals(listOf(0, 1, 2), host.gaps)
    }
}
