package dev.munia.android

/**
 * Chunked Relay dictation. Recording runs continuously; the Chunker cuts it into WAV chunks that
 * each fit one Host request (30 s / 960,044 bytes, inside the 1 MiB KoelRelay frame), preferring
 * a pause so words are not split.
 */
internal object ChunkPolicy {
    /** Look for a pause once a chunk is this long. */
    const val MIN_SECONDS = 20
    /** Always cut here, safely under the Host's 30 s per-request cap. */
    const val HARD_SECONDS = 28
    /** A pause at least this long counts as a cut point. */
    const val SILENCE_MS = 300
    /** RMS below this (about -37 dBFS) is treated as a pause. */
    const val SILENCE_RMS = 450.0

    // Live dictation (plan `live-dictation`) also cuts at the pauses between phrases.
    /** A live chunk is at least this long, so recognition keeps some context. */
    const val LIVE_MIN_MS = 2_000
    /** Audio above [SILENCE_RMS] a live chunk needs, so silence never makes a request. */
    const val LIVE_VOICED_MS = 1_000
    /** The voice check ignores this much at the two ends of a chunk together. */
    const val VOICE_CHECK_EDGES_MS = 160
    /**
     * The end of the pause is repeated at the start of the next live chunk. The voice check
     * measures the noise floor inside each chunk, so a short chunk of speech alone would fail it.
     */
    const val LIVE_LEAD_MS = 300
}

/**
 * Decides chunk boundaries from 16 kHz PCM as it is captured. [feed] returns true when the chunk
 * should end after the samples just fed; the caller then starts a new chunk and calls [reset].
 */
internal class Chunker(
    sampleRate: Int = SAMPLE_RATE,
    minSeconds: Int = ChunkPolicy.MIN_SECONDS,
    hardSeconds: Int = ChunkPolicy.HARD_SECONDS,
    silenceMs: Int = ChunkPolicy.SILENCE_MS,
    private val silenceRms: Double = ChunkPolicy.SILENCE_RMS,
    /** Set for live dictation: true while the host is ready for another chunk. Read on the capture thread. */
    private val liveReady: (() -> Boolean)? = null,
) {
    private val minSamples = minSeconds.toLong() * sampleRate
    private val hardSamples = hardSeconds.toLong() * sampleRate
    private val silenceSamples = silenceMs.toLong() * sampleRate / 1000
    private val liveMinSamples = ChunkPolicy.LIVE_MIN_MS.toLong() * sampleRate / 1000
    private val edgeSamples = ChunkPolicy.VOICE_CHECK_EDGES_MS.toLong() * sampleRate / 1000
    private val liveVoicedSamples = ChunkPolicy.LIVE_VOICED_MS.toLong() * sampleRate / 1000
    /** The most samples [reset] can ask the caller to repeat; 0 unless live. */
    val leadSamples = if (liveReady == null) 0 else ChunkPolicy.LIVE_LEAD_MS * sampleRate / 1000
    var samples = 0L
        private set
    private var silentRun = 0L
    private var voiced = 0L
    private var quiet = 0L

    fun feed(buffer: ShortArray, count: Int): Boolean {
        var energy = 0.0
        for (index in 0 until count) {
            val value = buffer[index].toDouble()
            energy += value * value
        }
        val rms = if (count == 0) 0.0 else Math.sqrt(energy / count)
        if (rms < silenceRms) {
            silentRun += count
            quiet += count
        } else {
            silentRun = 0
            voiced += count
        }
        samples += count
        return samples >= hardSamples || samples >= minSamples && silentRun >= silenceSamples || liveCut()
    }

    /**
     * The voice check, here and on the host, takes a chunk's quietest tenth as its noise floor.
     * Without that much quiet audio it would discard the phrase as noise, so keep recording.
     */
    private fun liveCut() = liveReady != null && samples >= liveMinSamples && voiced >= liveVoicedSamples &&
        silentRun >= silenceSamples && (quiet - edgeSamples) * 10 >= samples && liveReady.invoke()

    /** Starts the next chunk and returns how many of the last samples it repeats: only silence, and only when live. */
    fun reset(): Int {
        val repeated = minOf(silentRun, leadSamples.toLong())
        samples = repeated
        silentRun = repeated
        quiet = repeated
        voiced = 0
        return repeated.toInt()
    }
}

/** Live chunks go to a paired device only. Koelony Cloud keeps the longer chunks its limits expect. */
internal fun dictationChunker(live: Boolean, device: RelayDevice, session: RelayDictation): Chunker =
    if (live && !device.isHosted) Chunker(liveReady = session::idle) else Chunker()

/** The most recent [capacity] samples of a recording. */
internal class RecentSamples(private val capacity: Int) {
    private val ring = ShortArray(capacity)
    private var written = 0L

    fun push(buffer: ShortArray, count: Int) {
        if (capacity == 0) return
        for (index in 0 until count) ring[(written++ % capacity).toInt()] = buffer[index]
    }

    fun last(count: Int): ShortArray {
        require(count <= minOf(written, capacity.toLong())) { "Not enough recent audio." }
        return ShortArray(count) { ring[((written - count + it) % capacity).toInt()] }
    }
}

/** True for scripts written without spaces between words, such as Chinese and Japanese. */
private fun Char.isUnspaced(): Boolean {
    val block = Character.UnicodeBlock.of(this) ?: return false
    return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
        block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
        block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_B ||
        block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS ||
        block == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION ||
        block == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS ||
        block == Character.UnicodeBlock.HIRAGANA || block == Character.UnicodeBlock.KATAKANA
}

/**
 * Joins chunk transcripts in order: no space where either side is Chinese or Japanese text,
 * one space between other words. Blank parts are skipped.
 */
internal fun stitch(parts: List<String>): String = parts.map(String::trim).filter(String::isNotEmpty)
    .fold(StringBuilder()) { out, part ->
        if (out.isNotEmpty() && !out.last().isUnspaced() && !part.first().isUnspaced()) out.append(' ')
        out.append(part)
    }.toString()

/** One chunk's place in the recording, for naming gaps. */
internal data class ChunkSpan(val index: Int, val startMs: Long, val endMs: Long)

/**
 * The ordered results of one dictation session's chunks. Results may arrive in any order; text
 * and gaps are always reported in recording order.
 */
internal class ChunkLedger {
    private val spans = sortedMapOf<Int, ChunkSpan>()
    private val texts = mutableMapOf<Int, String>()
    private val failures = mutableMapOf<Int, RelayFailure>()

    fun add(span: ChunkSpan) {
        spans[span.index] = span
    }

    fun done(index: Int, text: String) {
        texts[index] = text
    }

    fun failed(index: Int, failure: RelayFailure) {
        failures[index] = failure
    }

    val count get() = spans.size
    val resolved get() = spans.keys.count { it in texts || it in failures }
    val pending get() = count - resolved
    val complete get() = pending == 0

    /** The stitched text of every chunk that succeeded, in order. */
    fun text(): String = stitch(spans.keys.mapNotNull(texts::get))

    /** Chunks that failed after their retry, in order. */
    fun gaps(): List<Pair<ChunkSpan, RelayFailure>> = spans.values.mapNotNull { span ->
        failures[span.index]?.let { span to it }
    }
}

/** "0:28–0:55" for a gap message. */
internal fun ChunkSpan.label(): String = "${clock((startMs / 1000).toInt())}–${clock(((endMs + 500) / 1000).toInt())}"
