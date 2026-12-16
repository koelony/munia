package dev.munia.android

import android.content.Context
import android.os.SystemClock

/**
 * One long Relay dictation, on the main thread. Chunks from [Capture] upload in recording order
 * while recording continues ([RelayClient] runs one request at a time). Connection admission may retry before a chunk is sent.
 * Each session (normally the whole recording, or 15 minutes at a time) commits its stitched
 * text once all of its chunks are resolved; failures become named gaps rather than losing text.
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
        /** Chunks resolved and still pending across all sessions, for a progress line. */
        fun connectionPending(waiting: Boolean)

        fun progress(done: Int, pending: Int)

        /** A session's text is ready. [last] is true for the session that ends the recording. */
        fun commit(text: String, gaps: List<Pair<ChunkSpan, RelayFailure>>, last: Boolean)
    }

    private class Session(val number: Int) {
        val ledger = ChunkLedger()
        var closed = false
        var last = false
        var committed = false
    }

    private val sessions = mutableListOf(Session(0))
    private var rolloverPending = false
    private var recordingFinished = false
    private var cancelled = false
    private data class Pending(val piece: CapturedChunk, val session: Session)
    private val waiting = ArrayDeque<Pending>()
    private var cancelUpload: (() -> Unit)? = null
    private var uploading = false

    private val current get() = sessions.last()

    init {
        if (device.isHosted) MuniaLog.i("Voice transport: hosted HTTPS")
        else MuniaLog.i("Relay transport: $RELAY_TRANSPORT_NOTE")
    }

    /** The next chunk to arrive ends the current session; later chunks start a new one. */
    fun rollover() {
        rolloverPending = true
    }

    fun chunk(piece: CapturedChunk) {
        if (cancelled) return deleteChunk(piece)
        val session = current
        session.ledger.add(ChunkSpan(piece.index, piece.startMs, piece.endMs))
        if (piece.last || rolloverPending) {
            session.closed = true
            session.last = piece.last
            rolloverPending = false
            if (!piece.last) sessions += Session(session.number + 1)
        }
        waiting.addLast(Pending(piece, session))
        report()
        sendNext()
    }

    /** Recording ended without a final chunk (for example nothing after the last cut). */
    fun recordingEnded() {
        recordingFinished = true
        val session = current
        if (!session.closed) {
            session.closed = true
            session.last = true
        }
        settle()
    }

    /** Stops listening: unsent chunks are deleted and late results are ignored. */
    fun cancel() {
        cancelled = true
        cancelUpload?.invoke()
        cancelUpload = null
        waiting.forEach { deleteChunk(it.piece) }
        waiting.clear()
    }

    private fun sendNext() {
        if (cancelled || uploading) return
        val next = waiting.firstOrNull() ?: return
        uploading = true
        send(next)
    }

    private fun send(next: Pending) {
        val (piece, session) = next
        val rejection = relayRejection((piece.endMs - piece.startMs).toInt(), 0)
        if (rejection != null) {
            val failure = if (device.isHosted) RelayFailure.HOSTED_TOO_LARGE else rejection
            return resolve(piece, session, null, failure)
        }
        val started = SystemClock.elapsedRealtime()
        cancelUpload = upload(piece) { event ->
            if (cancelled) return@upload
            val took = SystemClock.elapsedRealtime() - started
            when (event) {
                RelayEvent.WaitingForConnection, RelayEvent.Reconnecting -> listener.connectionPending(true)
                RelayEvent.Sending -> listener.connectionPending(false)
                RelayEvent.NoSpeech -> resolve(piece, session, "", null)
                is RelayEvent.Transcript -> {
                    val count = if (device.isHosted) "" else ", ${event.text.length} chars"
                    MuniaLog.i("Chunk ${piece.index} done: $took ms$count")
                    resolve(piece, session, event.text, null)
                }
                is RelayEvent.Failed -> {
                    MuniaLog.i("Chunk ${piece.index} failed: ${event.failure.kind} after $took ms")
                    resolve(piece, session, null, event.failure, expireQueue = event.admissionExpired)
                }
                else -> Unit
            }
        }
    }

    private fun resolve(
        piece: CapturedChunk, session: Session, text: String?, failure: RelayFailure?, expireQueue: Boolean = false,
    ) {
        cancelUpload = null
        waiting.removeFirst()
        uploading = false
        listener.connectionPending(false)
        deleteChunk(piece)
        if (text != null) session.ledger.done(piece.index, text) else session.ledger.failed(piece.index, failure ?: RelayFailure.OTHER)
        if (expireQueue) {
            while (waiting.isNotEmpty()) {
                val next = waiting.removeFirst()
                next.session.ledger.failed(next.piece.index, RelayFailure.TIMEOUT)
                deleteChunk(next.piece)
            }
        }
        report()
        settle()
        sendNext()
    }

    private fun deleteChunk(piece: CapturedChunk) {
        RelayHealth.onMetadata { piece.file.delete() }
    }

    private fun settle() {
        // Retries may finish after later sessions. Deliver closed sessions in recording order.
        for (session in sessions) {
            if (session.committed) continue
            if (!session.closed || !session.ledger.complete || session.last && !recordingFinished) return
            session.committed = true
            listener.commit(session.ledger.text(), session.ledger.gaps(), session.last)
        }
    }

    private fun report() {
        listener.progress(sessions.sumOf { it.ledger.resolved }, sessions.sumOf { it.ledger.pending })
    }
}
