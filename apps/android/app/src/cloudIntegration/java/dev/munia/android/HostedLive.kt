package dev.munia.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject

/** Names a chunk of a hold as `hold.chunk`, with `.last` when nothing follows. A socket names just the hold. */
internal const val HOLD_HEADER = "x-koel-hold"
/** How the service names live audio over a WebSocket in its capabilities. */
internal const val LIVE_SOCKET = "socket"

internal val liveWork = Executors.newCachedThreadPool { task -> Thread(task, "live-text").apply { isDaemon = true } }

// A WebSocket needs HTTP/1.1. With the same protocols, it takes over the connection that [warmLiveHold] opened.
private val socketClient = hostedClient.newBuilder().protocols(listOf(Protocol.HTTP_1_1)).build()

/** Live text for a hold that starts now. Where the service has none, each finished chunk is an ordinary request. */
internal fun openLiveHold(context: Context, route: DictationRoute, draft: LiveDraft): LiveHold? {
    val app = context.applicationContext
    val hold = UUID.randomUUID().toString()
    val main = Handler(Looper.getMainLooper())
    val device = checkNotNull(route.origin.device)
    return LiveStream(
        socketOpener(app, route, hold),
        words = {
            val token = checkNotNull(route.origin.accountSession)
            route.hostedDictionary?.speech?.takeIf { AccountService(app).hostedState(token).dictionarySupport(speech = true) == true }
        },
        post = { main.post(it) },
        later = { wait, action ->
            val task = Runnable(action)
            main.postDelayed(task, wait);
            { main.removeCallbacks(task) }
        },
        now = SystemClock::elapsedRealtime,
        draft = draft,
        receipts = route.receipts,
        current = route::isCurrent,
        // Counted once, whatever the live connection already did with the same chunk.
        whole = { piece, onEvent ->
            RelayClient.transcribe(app, device, piece.file, keepFile = true, route = route,
                chunk = "$hold.${piece.index}${if (piece.last) ".last" else ""}", onEvent = onEvent)
        },
    ).also { it.start() }
}

/** Opens connections as the finger lands, so a hold that follows finds them ready. No audio and no words are sent. */
internal fun warmLiveHold(context: Context) {
    val app = context.applicationContext
    liveWork.execute {
        runCatching {
            val device = SpeechSetup(app).relay?.takeIf { it.isHosted } ?: return@execute
            val origin = RelayHealth.origin(app, device)
            val service = AccountService(app)
            if (!offersLiveText(app, origin)) return@execute
            // Cloudflare's edge answers this itself. The service behind it does no work for it.
            val knock = Request.Builder().url("${service.api}/cdn-cgi/trace").build()
            for (client in listOf(socketClient, hostedClient)) {
                liveWork.execute { runCatching { client.newCall(knock).execute().use { it.body?.bytes() } } }
            }
        }
    }
}

/** Asks the service at most every five minutes. Not on the main thread. */
private fun offersLiveText(app: Context, origin: HealthTarget): Boolean {
    val token = origin.accountSession ?: throw RelayException(RelayFailure.HOSTED_SIGN_IN.kind)
    val session = AccountService(app).hostedState(token)
    session.liveSupport()?.let { return it }
    hostedTransport(app, origin).checkCapabilities()
    return session.liveSupport() == true
}

private fun socketOpener(app: Context, route: DictationRoute, hold: String): LiveOpener = { events ->
    val service = AccountService(app)
    val token = route.origin.accountSession ?: throw RelayException(RelayFailure.HOSTED_SIGN_IN.kind)
    if (!offersLiveText(app, route.origin)) throw RelayException("unsupported")
    val request = Request.Builder().url("${service.api}/inference/v1/host")
        .header("Authorization", service.hostedAuthorization(token)).header(HOLD_HEADER, hold).build()
    LiveSocket.open(request, service.hostedState(token), events)
}

/** One hold over a WebSocket. OkHttp keeps what is sent before it is open. */
internal class LiveSocket private constructor(
    private val session: HostedSession, private val events: LiveLinkEvents,
) : WebSocketListener(), LiveLink {
    private lateinit var socket: WebSocket
    @Volatile private var opened = false

    override fun text(message: String) { socket.send(message) }
    override fun audio(frame: ByteArray) { socket.send(frame.toByteString()) }

    override fun close() {
        session.remove(this)
        if (opened) socket.close(NORMAL, null) else socket.cancel()
    }

    override fun onOpen(webSocket: WebSocket, response: Response) {
        opened = true
        events.connected()
    }

    override fun onMessage(webSocket: WebSocket, text: String) = events.message(text)

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(NORMAL, null)
        session.remove(this)
        events.closed("lost")
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        session.remove(this)
        val refusal = response?.takeIf { it.code != 101 }?.let(::liveRefusal)
        events.closed(refusal ?: if (opened) "lost" else RelayFailure.HOSTED_NETWORK.kind)
    }

    companion object {
        private const val NORMAL = 1000

        fun open(request: Request, session: HostedSession, events: LiveLinkEvents): LiveLink {
            session.checkActive()
            return LiveSocket(session, events).also {
                it.socket = socketClient.newWebSocket(request, it)
                session.register(it)
            }
        }
    }
}

/** Why the service refused a hold. Only its short code, never the rest of the answer. */
private fun liveRefusal(response: Response): String = runCatching {
    JSONObject(response.peekBody(1024).string()).getString("error").takeIf { it.matches(liveCode) }
}.getOrNull() ?: "refused"

private val liveCode = Regex("[a-z_]{1,40}")

/**
 * Sends a hold's audio while it is spoken and collects the text. Whatever goes wrong, each finished chunk
 * still has its own file, which then goes out as an ordinary request. There is no second connection in the
 * same hold: it would have to send the open chunk again.
 */
internal class LiveStream(
    private val open: LiveOpener,
    private val words: () -> String?,
    private val post: (() -> Unit) -> Unit,
    private val later: (Long, () -> Unit) -> (() -> Unit),
    private val now: () -> Long,
    private val draft: LiveDraft,
    private val receipts: DictationReceipts?,
    private val current: () -> Boolean,
    private val whole: (CapturedChunk, (RelayEvent) -> Unit) -> (() -> Unit),
) : LiveHold, LiveLinkEvents {
    private class Final(val text: String, val receipt: String?)
    private class Waiting(val piece: CapturedChunk, val onEvent: (RelayEvent) -> Unit) {
        var checked = false
        var voice: RelayVoice? = null
        var stopTimer: () -> Unit = {}
        var cancel: () -> Unit = {}
        var over = false
    }

    // Sending, guarded by this.
    private val frame = ByteArray(FRAME_BYTES)
    private var filled = 0
    private var frames = 0
    private val backlog = ArrayDeque<Any>()
    private var link: LiveLink? = null
    private var shut = false

    // Receiving, on the main thread.
    private val startedAt = now()
    private var readyMs = -1L
    private val finals = mutableMapOf<Int, Final>()
    private val failed = mutableSetOf<Int>()
    private var waiting: Waiting? = null
    private var outcome: String? = null
    private var overMs = -1L
    private val modelMs = mutableListOf<Long>()
    private var delivered = 0
    private var fallbacks = 0
    private var closed = false
    private var streamed = false

    @Volatile override var streaming = false
        private set

    fun start() = liveWork.execute {
        try {
            val opened = open(this)
            val start = words()?.let { JSONObject().put("t", "start").put("words", JSONObject(it).getJSONArray("words")).toString() }
            synchronized(this) {
                if (shut) return@synchronized opened.close()
                start?.let(opened::text)
                backlog.forEach { deliver(opened, it) }
                backlog.clear()
                link = opened
            }
        } catch (error: Exception) {
            closed((error as? RelayException)?.kind ?: "internal")
        }
    }

    override fun samples(buffer: ShortArray, count: Int) = synchronized(this) {
        for (index in 0 until count) {
            val sample = buffer[index].toInt()
            frame[filled++] = sample.toByte()
            frame[filled++] = (sample shr 8).toByte()
            if (filled >= if (frames < QUICK_FRAMES) QUICK_FRAME_BYTES else frame.size) flush()
        }
    }

    override fun cut() = synchronized(this) {
        flush()
        send(CUT)
    }

    override fun quiet() = send(PING)

    override fun end() = send(END)

    private fun flush() {
        if (filled > 0) {
            send(frame.copyOf(filled))
            frames++
        }
        filled = 0
    }

    private fun send(item: Any) = synchronized(this) {
        val open = link
        if (shut) Unit
        else if (open != null) deliver(open, item)
        else if (backlog.size < MAX_BACKLOG) backlog.addLast(item)
        else closed(RelayFailure.HOSTED_TIMEOUT.kind)
    }

    private fun deliver(link: LiveLink, item: Any) = if (item is ByteArray) link.audio(item) else link.text(item as String)

    override fun message(text: String) {
        val message = runCatching { JSONObject(text) }.getOrNull() ?: return closed("protocol")
        post { take(message) }
    }

    override fun connected() = post { streamed = true }

    override fun closed(outcome: String) = post { lose(outcome) }

    private fun take(message: JSONObject) {
        if (closed || outcome != null) return
        val chunk = message.optInt("chunk", -1)
        when (message.optString("t")) {
            "ready" -> {
                readyMs = now() - startedAt
                streaming = true
                waiting?.let(::expect)
            }
            "draft" -> {
                val took = message.optLong("model_ms")
                modelMs += took
                draft(chunk, message.optString("text"), took)
            }
            "final" -> {
                finals[chunk] = Final(message.optString("text"), message.optString("receipt").ifEmpty { null })
                settle()
            }
            "failed" -> {
                failed += chunk
                settle()
            }
            "done" -> lose("ok")
            "error" -> lose(message.optString("error").takeIf { it.matches(liveCode) } ?: "protocol")
        }
    }

    /** The connection is over. Finals that arrived still count. */
    private fun lose(why: String) {
        if (outcome != null) return
        outcome = why
        overMs = now() - startedAt
        streaming = false
        synchronized(this) {
            shut = true
            backlog.clear()
            link.also { link = null }
        }?.close()
        settle()
    }

    override fun finish(piece: CapturedChunk, onEvent: (RelayEvent) -> Unit): () -> Unit {
        val waiting = Waiting(piece, onEvent)
        this.waiting = waiting
        expect(waiting)
        liveWork.execute {
            val voice = runCatching { RelayVoice.measure(piece.file.readBytes()) }.getOrNull()
            post {
                waiting.checked = true
                waiting.voice = voice
                settle()
            }
        }
        return {
            waiting.over = true
            waiting.stopTimer()
            waiting.cancel()
        }
    }

    /** An ordinary request takes about as long as this, so waiting longer for a live answer gains nothing. */
    private fun expect(waiting: Waiting) {
        waiting.stopTimer()
        val audio = waiting.piece.endMs - waiting.piece.startMs
        waiting.stopTimer = later(if (streaming) FINAL_WAIT_MS + audio / 10 else READY_WAIT_MS) {
            if (!waiting.over) lose(RelayFailure.HOSTED_TIMEOUT.kind)
        }
    }

    private fun settle() {
        val waiting = waiting?.takeIf { it.checked && !it.over } ?: return
        val index = waiting.piece.index
        val final = finals[index]
        // Only a muted microphone is certain here. Otherwise the service decides: it has heard the same audio, and
        // it gives no text for sounds that it can't make out. A soft voice in a noisy place can fail any other check.
        val silent = waiting.voice?.hasSignal == false
        if (!silent && final == null && index !in failed && outcome == null) return
        waiting.over = true
        waiting.stopTimer()
        this.waiting = null
        if (silent) {
            waiting.voice?.logNoWords("service")
            return waiting.onEvent(nothingHeard())
        }
        if (final == null || !current()) {
            fallbacks++
            // The ordinary request has its own check for speech.
            waiting.cancel = whole(waiting.piece) { waiting.onEvent(if (it == RelayEvent.NoSpeech) nothingHeard() else it) }
            return
        }
        delivered++
        val text = if (waiting.voice?.suppressesCantoneseEcho(final.text) == true) "" else final.text
        if (text.isBlank()) waiting.voice?.logNoWords("service")
        receipts?.remember(text, final.receipt)
        waiting.onEvent(RelayEvent.Transcript(text, "hosted"))
    }

    /** [RelayEvent.NoSpeech] means that no audio left the device. */
    private fun nothingHeard() = if (streamed) RelayEvent.Transcript("", "hosted") else RelayEvent.NoSpeech

    override fun close() {
        if (closed) return
        closed = true
        if (outcome == null) {
            send(CANCEL)
            lose("cancelled")
        }
        finals.clear()
        MuniaLog.i("Live text outcome=$outcome ready_ms=$readyMs over_ms=$overMs drafts=${modelMs.size} " +
            "model_ms=${modelMs.sorted().getOrElse(modelMs.size / 2) { -1 }} finals=$delivered fallbacks=$fallbacks")
    }

    private companion object {
        /** 200 ms at a time for the first second, so the first words come soon. */
        const val QUICK_FRAME_BYTES = SAMPLE_RATE / 5 * 2
        const val QUICK_FRAMES = 5
        /** Then 400 ms, the shortest time between two drafts. Each message costs the service some work. */
        const val FRAME_BYTES = 2 * QUICK_FRAME_BYTES
        /** The service allows for ten seconds of speech before a connection is open. */
        const val MAX_BACKLOG = 26
        const val FINAL_WAIT_MS = 4_000L
        const val READY_WAIT_MS = 1_500L
        const val PING = """{"t":"ping"}"""
        const val CUT = """{"t":"cut"}"""
        const val END = """{"t":"end"}"""
        const val CANCEL = """{"t":"cancel"}"""
    }
}
