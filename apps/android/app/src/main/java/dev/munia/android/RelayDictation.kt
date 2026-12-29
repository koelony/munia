package dev.munia.android

import android.content.Context
import android.os.SystemClock

/**
 * One long Relay dictation, on the main thread. Chunks from [Capture] upload in recording order
 * while recording continues ([RelayClient] runs one request at a time). Connection admission may retry before a chunk is sent.
 * Commit once after capture ends and every chunk is resolved, preserving named gaps on failure.
 */
internal class RelayDictation(
    context: Context,
    private val device: RelayDevice,
    private val listener: Listener,
    route: DictationRoute? = null,
    private val upload: (CapturedChunk, (RelayEvent) -> Unit) -> (() -> Unit) = { piece, onEvent ->
        RelayClient.transcribe(context, device, piece.file, keepFile = true, route = route, onEvent = onEvent)
    },
) {
    interface Listener {
        fun connectionPending(waiting: Boolean)

        fun progress(done: Int, pending: Int)

        /** One chunk has its final words. Hold to talk shows them at once. */
        fun heard(index: Int, text: String) = Unit

        /** The complete recording is ready. */
        fun commit(text: String, gaps: List<Pair<ChunkSpan, RelayFailure>>)
    }

    private val ledger = ChunkLedger()
    private var recordingFinished = false
    private var endedAt = 0L
    private var committed = false
    private var cancelled = false
    private var sent = false
    private val waiting = ArrayDeque<CapturedChunk>()
    private var cancelUpload: (() -> Unit)? = null
    private var uploading = false

    /** True when no chunk is queued or being transcribed. Read from the capture thread. */
    @Volatile var idle = true
        private set

    /** True when the whole recording held no speech, so none of it left the device. */
    val nothingSent get() = committed && !sent

    init {
        SpeechCheck.prepare(context)
        if (device.isHosted) MuniaLog.i("Voice transport: hosted HTTPS")
        else MuniaLog.i("Relay transport: $RELAY_TRANSPORT_NOTE")
    }

    fun chunk(piece: CapturedChunk) {
        if (cancelled || recordingFinished) return deleteChunk(piece)
        ledger.add(ChunkSpan(piece.index, piece.startMs, piece.endMs))
        // A joined ending holds the previous chunk too. Skip that one unless it is already on its way.
        if (piece.joinsPrevious && waiting.size > 1) deleteChunk(waiting.removeLast())
        waiting.addLast(piece)
        idle = false
        report()
        sendNext()
    }

    /** Capture posts this after the last chunk, even if the deadline fell exactly on a cut. */
    fun recordingEnded() {
        recordingFinished = true
        endedAt = SystemClock.elapsedRealtime()
        settle()
    }

    /** Stops listening: unsent chunks are deleted and late results are ignored. */
    fun cancel() {
        cancelled = true
        cancelUpload?.invoke()
        cancelUpload = null
        waiting.forEach(::deleteChunk)
        waiting.clear()
    }

    private fun sendNext() {
        if (cancelled || uploading) return
        val next = waiting.firstOrNull() ?: return
        uploading = true
        send(next)
    }

    private fun send(piece: CapturedChunk) {
        val rejection = relayRejection((piece.endMs - piece.audioStartMs).toInt(), 0)
        if (rejection != null) {
            val failure = if (device.isHosted) RelayFailure.HOSTED_TOO_LARGE else rejection
            return resolve(piece, null, failure)
        }
        val started = SystemClock.elapsedRealtime()
        cancelUpload = upload(piece) { event ->
            if (cancelled) return@upload
            val took = SystemClock.elapsedRealtime() - started
            when (event) {
                RelayEvent.WaitingForConnection, RelayEvent.Reconnecting -> listener.connectionPending(true)
                RelayEvent.Sending -> listener.connectionPending(false)
                RelayEvent.NoSpeech -> resolve(piece, "", null, unheard = true)
                is RelayEvent.Transcript -> {
                    val count = if (device.isHosted) "" else ", ${event.text.length} chars"
                    MuniaLog.i("Chunk ${piece.index} done: $took ms$count")
                    resolve(piece, event.text, null)
                }
                is RelayEvent.Failed -> {
                    MuniaLog.i("Chunk ${piece.index} failed: ${event.failure.kind} after $took ms")
                    resolve(piece, null, event.failure, expireQueue = event.admissionExpired)
                }
                else -> Unit
            }
        }
    }

    private fun resolve(
        piece: CapturedChunk, text: String?, failure: RelayFailure?, expireQueue: Boolean = false, unheard: Boolean = false,
    ) {
        cancelUpload = null
        if (!unheard) sent = true
        waiting.removeFirst()
        uploading = false
        listener.connectionPending(false)
        deleteChunk(piece)
        if (text != null) {
            ledger.done(piece.index, text, piece.joinsPrevious)
            if (piece.joinsPrevious) listener.heard(piece.index - 1, ledger.text(piece.index - 1))
            listener.heard(piece.index, ledger.text(piece.index))
        } else ledger.failed(piece.index, failure ?: RelayFailure.OTHER, piece.joinsPrevious)
        if (expireQueue) {
            while (waiting.isNotEmpty()) {
                val next = waiting.removeFirst()
                ledger.failed(next.index, RelayFailure.TIMEOUT, next.joinsPrevious)
                deleteChunk(next)
            }
        }
        idle = waiting.isEmpty()
        report()
        settle()
        sendNext()
    }

    private fun deleteChunk(piece: CapturedChunk) {
        RelayHealth.onMetadata { piece.file.delete() }
    }

    private fun settle() {
        if (cancelled || committed || !recordingFinished || !ledger.complete) return
        committed = true
        MuniaLog.i("Speech ready ${SystemClock.elapsedRealtime() - endedAt} ms after recording ended, chunks=${ledger.count}")
        listener.commit(ledger.text(), ledger.gaps())
    }

    private fun report() {
        listener.progress(ledger.resolved, ledger.pending)
    }
}
