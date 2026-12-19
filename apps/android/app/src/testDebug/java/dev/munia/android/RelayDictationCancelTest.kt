package dev.munia.android

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class RelayDictationCancelTest {
    @Test fun tenMinutesOfQueuedChunksDeliverOneOrderedResultIncludingTheTail() {
        val context = RuntimeEnvironment.getApplication()
        val device = RelayDevice("127.0.0.1:9000", "01".repeat(32), "Test")
        val results = mutableListOf<String>()
        val listener = object : RelayDictation.Listener {
            override fun connectionPending(waiting: Boolean) {}
            override fun progress(done: Int, pending: Int) {}
            override fun commit(text: String, gaps: List<Pair<ChunkSpan, RelayFailure>>) {
                assertTrue(gaps.isEmpty())
                results += text
            }
        }
        val callbacks = ArrayDeque<(RelayEvent) -> Unit>()
        val take = RelayDictation(context, device, listener, upload = { _, callback ->
            callbacks.addLast(callback)
            val cancel: () -> Unit = {}
            cancel
        })
        val end = stopAfterMillis(RECORDING_LIMIT_SECONDS)
        val step = ChunkPolicy.HARD_SECONDS * 1000L
        val starts = 0L until end step step
        starts.forEachIndexed { i, start ->
            val file = java.io.File.createTempFile("chunk", ".wav", context.cacheDir)
            take.chunk(CapturedChunk(i, file, start, minOf(start + step, end)))
        }
        take.recordingEnded()
        assertEquals(22, starts.count())
        repeat(starts.count()) { i ->
            assertTrue(results.isEmpty())
            assertEquals(1, callbacks.size)
            callbacks.removeFirst()(RelayEvent.Transcript(i.toString(), "fixture"))
        }
        assertEquals(listOf((0 until starts.count()).joinToString(" ")), results)
    }

    @Test fun cancelWhileAdmittingFirstChunkPreventsBothChunksFromSending() {
        val context = RuntimeEnvironment.getApplication()
        val device = RelayDevice("127.0.0.1:9000", "01".repeat(32), "Test")
        val jobs = mutableListOf<RelayJobDeadline>()
        val listener = object : RelayDictation.Listener {
            override fun connectionPending(waiting: Boolean) {}
            override fun progress(done: Int, pending: Int) {}
            override fun commit(text: String, gaps: List<Pair<ChunkSpan, RelayFailure>>) =
                error("Cancelled take committed")
        }
        val take = RelayDictation(context, device, listener, upload = { _, _ ->
            val job = RelayJobDeadline({ 0L }, 45_000L)
            jobs.add(job)
            val cancel: () -> Unit = { job.finish() }
            cancel
        })
        repeat(2) { i ->
            val file = java.io.File.createTempFile("chunk", ".wav", context.cacheDir)
            take.chunk(CapturedChunk(i, file, i * 100L, (i + 1) * 100L))
        }
        take.cancel()
        assertFalse(jobs.single().startSending())
    }
}
