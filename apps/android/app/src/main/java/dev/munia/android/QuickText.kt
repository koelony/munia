package dev.munia.android

import android.text.SpannableString
import android.text.Spanned
import android.text.style.UnderlineSpan
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The chunk being recorded, copied while it is still open. [levels] has one entry per voice window. */
internal class OpenAudio(val index: Int, samples: ShortArray, private val levels: DoubleArray) {
    val milliseconds = samples.size * 1000L / SAMPLE_RATE
    val wave: ByteArray = ByteBuffer.allocate(WAVE_HEADER_BYTES + samples.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
        put(WaveFile.header(samples.size * 2L))
        asShortBuffer().put(samples)
    }.array()

    /** Milliseconds of voice after the first [after] milliseconds, by the voice check's own threshold. */
    fun voicedMs(after: Long = 0): Int {
        val edge = RelayVoice.EDGE_WINDOWS
        if (levels.size <= 2 * edge) return 0
        val threshold = RelayVoice.of(0, levels.copyOfRange(edge, levels.size - edge)).thresholdDb
        val from = maxOf(edge, (after / RelayVoice.WINDOW_MS).toInt())
        return (from until levels.size).count { levels[it] >= threshold } * RelayVoice.WINDOW_MS
    }
}

/**
 * When the next quick request may start (plan `hold-to-talk`). Each one repeats the open chunk, so three
 * limits apply: a readable rhythm, at most half of the host's time, and a bounded amount of audio sent.
 */
internal class QuickTextPace(private val metered: Boolean = false) {
    private var failures = 0
    @Volatile private var relayed = false
    private var lastTook = 0L

    /** Recognition is too slow to repeat a long chunk. Read from the capture thread. */
    @Volatile var slow = false
        private set
    val stopped get() = failures >= MAX_FAILURES

    fun thrifty(heldMs: Long) = relayed || heldMs >= LONG_HOLD_MS || metered

    fun answered(took: Long, path: String) {
        failures = 0
        lastTook = took
        slow = took > SLOW_MS
        relayed = path == "relay"
    }

    fun failed(took: Long) {
        failures++
        lastTook = took
    }

    /** The shortest time between the start of the last request and the next one. */
    fun interval(audioMs: Long, heldMs: Long): Long {
        if (failures > 0) return FAILURE_WAIT_MS * failures
        return maxOf(MIN_INTERVAL_MS, 2 * lastTook, audioMs / if (thrifty(heldMs)) THRIFTY_RATE else NORMAL_RATE)
    }

    companion object {
        const val MIN_INTERVAL_MS = 500L
        const val SLOW_MS = 600L
        /** Less audio than this rarely holds a whole word. */
        const val FIRST_AUDIO_MS = 700L
        private const val FAILURE_WAIT_MS = 2_000L
        private const val MAX_FAILURES = 3
        /** After this long, spend less of the battery, the network and the host. */
        private const val LONG_HOLD_MS = 60_000L
        /** Quick requests upload at most this many seconds of audio per second. */
        private const val NORMAL_RATE = 16
        private const val THRIFTY_RATE = 3
    }
}

/** The words of a hold. Those after the first [settled] characters can still change. */
internal data class LiveWords(val text: String, val settled: Int = text.length)

/**
 * Quick text for one hold (plan `hold-to-talk`), on the main thread. While the finger is down it asks for the
 * open chunk again and again, one request at a time. A finished chunk always replaces its drafts. Koelony Cloud
 * takes the audio as it is spoken, so there is no [ask] and drafts come from [drafted]: no speech is sent twice.
 */
internal class QuickText(
    private val now: () -> Long,
    private val later: (Long, () -> Unit) -> (() -> Unit),
    private val peek: ((OpenAudio) -> Unit) -> Unit,
    private val ask: QuickRequest?,
    /** False while a finished chunk waits, or while the finger may be about to drag. */
    private val ready: () -> Boolean,
    private val pace: QuickTextPace,
    /** Too many requests failed, so no more go out. */
    private val stopped: () -> Unit = {},
    private val show: (LiveWords) -> Unit,
) {
    private val finished = sortedMapOf<Int, String>()
    private val drafts = sortedMapOf<Int, String>()
    @Volatile private var startedAt = 0L
    private var sentIndex = -1
    private var sentMs = 0L
    private var listening = false
    private var cancelled = false
    private var complete = false
    private var cancelTimer: (() -> Unit)? = null
    private var cancelRequest: (() -> Unit)? = null

    /** For the end-of-hold log line. */
    var firstTextMs = -1L
        private set
    var updates = 0
        private set
    var requests = 0
        private set
    var failures = 0
        private set
    var sentAudioMs = 0L
        private set

    /** Everything heard so far: each chunk's own transcript, or its latest draft. */
    val words: LiveWords get() {
        val chunks = (finished.keys + drafts.keys).sorted()
        val parts = chunks.map { finished[it] ?: drafts.getValue(it) }
        val text = joinPhrases(parts)
        if (complete) return LiveWords(if (parts.count(String::isNotBlank) > 1) withLastStop(text) else text)
        val settled = joinPhrases(chunks.takeWhile { it in finished }.map(finished::getValue))
        return LiveWords(text, if (text.startsWith(settled)) settled.length else 0)
    }
    val text: String get() = words.text

    /** Milliseconds since the microphone opened. */
    val elapsed: Long get() = if (startedAt == 0L) 0 else now() - startedAt

    /** True when repeating a long chunk costs too much, so it should end at the next pause. Read from the capture thread. */
    val prefersPhrases: Boolean get() = pace.slow || pace.thrifty(elapsed)

    /** The microphone is open. */
    fun start() {
        startedAt = now()
        if (ask == null || cancelled) return
        listening = true
        schedule(QuickTextPace.FIRST_AUDIO_MS)
    }

    /** A chunk of the recording has its transcript, which outranks every draft of it. */
    fun heard(index: Int, words: String) {
        if (cancelled) return
        finished[index] = words
        drafts.remove(index)
        publish()
    }

    /** A draft that nobody had to ask for. [took] is how long recognition needed. */
    fun drafted(index: Int, words: String, took: Long) {
        if (cancelled) return
        pace.answered(took, "")
        draft(index, words)
    }

    /** The recording ended. An answer already on its way still counts until its chunk is finished. */
    fun stop() {
        listening = false
        cancelTimer?.invoke()
        cancelTimer = null
    }

    /** Every chunk has its transcript. */
    fun complete() {
        stop()
        complete = true
    }

    /** Nothing that arrives from now on is shown. */
    fun cancel() {
        cancelled = true
        stop()
        cancelRequest?.invoke()
        cancelRequest = null
    }

    private fun schedule(delay: Long) {
        cancelTimer?.invoke()
        cancelTimer = later(maxOf(0, delay)) {
            cancelTimer = null
            if (listening) {
                if (ready()) peek(::consider) else schedule(RECHECK_MS)
            }
        }
    }

    private fun consider(audio: OpenAudio) {
        if (!listening || cancelRequest != null) return
        val known = if (audio.index == sentIndex) sentMs else 0
        val enough = if (known == 0L) audio.milliseconds >= QuickTextPace.FIRST_AUDIO_MS && audio.voicedMs() >= FIRST_VOICE_MS
            else audio.voicedMs(known) >= NEW_VOICE_MS
        // The finger can start to move while the audio is copied.
        if (!enough || !ready()) return schedule(RECHECK_MS)
        val sentAt = now()
        sentIndex = audio.index
        sentMs = audio.milliseconds
        requests++
        sentAudioMs += audio.milliseconds
        var answered = false
        val send = checkNotNull(ask)
        val cancel = send(audio) { event ->
            val words = when (event) {
                is RelayEvent.Transcript -> event.text
                RelayEvent.NoSpeech -> ""
                is RelayEvent.Failed -> null
                else -> return@send
            }
            if (answered || cancelled) return@send
            answered = true
            cancelRequest = null
            val took = now() - sentAt
            if (words == null) {
                failures++
                pace.failed(took)
            } else {
                pace.answered(took, (event as? RelayEvent.Transcript)?.path.orEmpty())
                draft(audio.index, words)
            }
            val interval = pace.interval(audio.milliseconds, elapsed)
            MuniaLog.i("Quick text audio_ms=${audio.milliseconds} took_ms=$took " +
                "outcome=${if (words == null) "failed" else if (words.isBlank()) "empty" else "ok"} interval_ms=$interval")
            if (pace.stopped) stopped()
            else if (listening) schedule(sentAt + interval - now())
        }
        if (!answered) cancelRequest = cancel
    }

    private fun draft(index: Int, words: String) {
        // The voice went quiet or the chunk is finished: keep what is there.
        if (index in finished) return
        // The end of an unfinished sentence often gets a full stop that the next draft takes back.
        val open = words.trim().trimEnd('。', '.', '，', ',')
        if (open.isEmpty()) return
        drafts[index] = open
        publish()
    }

    private var shown = LiveWords("", 0)

    private fun publish() {
        val next = words
        if (next == shown) return
        val same = next.text == shown.text
        shown = next
        if (same) return show(next)
        updates++
        if (firstTextMs < 0) firstTextMs = elapsed
        show(next)
    }

    private companion object {
        const val FIRST_VOICE_MS = 300
        const val NEW_VOICE_MS = 200
        const val RECHECK_MS = 100L
    }
}

/** The last part of [text] that fits a small preview. Never splits a surrogate pair. */
internal fun quickTail(text: String, limit: Int = 60): String {
    if (text.length <= limit) return text
    val cut = text.length - limit
    return "…" + text.substring(if (Character.isLowSurrogate(text[cut])) cut + 1 else cut).trimStart()
}

/**
 * Quick text for the card beside the bubble: all of it when the field can't take it, otherwise only the words that
 * can still change. Those have a line under them. The field itself never gets a style, because some apps would keep
 * it in the text, some would drop it, and a keyboard may take it away.
 */
internal fun cardText(words: LiveWords, inField: Boolean): CharSequence {
    val open = words.text.length - words.settled
    if (inField && open == 0) return ""
    val shown = quickTail(if (inField) words.text.substring(words.settled).trimStart(::isPause) else words.text)
    if (open == 0) return shown
    return SpannableString(shown).apply { setSpan(UnderlineSpan(), maxOf(0, length - open), length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
}
