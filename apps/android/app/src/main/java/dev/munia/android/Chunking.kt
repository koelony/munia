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
    /** Set for a hold, which also ends chunks at earlier pauses. */
    val live: LivePhrase? = null,
) {
    private val minSamples = minSeconds.toLong() * sampleRate
    private val hardSamples = hardSeconds.toLong() * sampleRate
    private val silenceSamples = silenceMs.toLong() * sampleRate / 1000
    var samples = 0L
        private set
    private var silentRun = 0L

    fun feed(buffer: ShortArray, count: Int): Boolean {
        var energy = 0.0
        for (index in 0 until count) {
            val value = buffer[index].toDouble()
            energy += value * value
        }
        val rms = if (count == 0) 0.0 else Math.sqrt(energy / count)
        silentRun = if (rms < silenceRms) silentRun + count else 0
        samples += count
        live?.push(buffer, count)
        return samples >= hardSamples || samples >= minSamples && silentRun >= silenceSamples || live?.ended == true
    }

    /** Starts the next chunk and returns how many of the last samples it repeats: 0 unless live. */
    fun reset(): Int = startWith(live?.next() ?: 0)

    /** Takes audio in place of [feed] while [LivePhrase.resting], and returns what [reset] does. */
    fun rest(buffer: ShortArray, count: Int): Int = startWith(checkNotNull(live).rest(buffer, count))

    private fun startWith(repeated: Int): Int {
        samples = repeated.toLong()
        silentRun = samples
        return repeated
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

    /**
     * With [joinsPrevious], [text] covers the chunk before [index] as well and replaces its result.
     * An empty answer never erases words that were already recognised.
     */
    fun done(index: Int, text: String, joinsPrevious: Boolean = false) {
        if (!joinsPrevious) {
            texts[index] = text
            return
        }
        if (text.isNotBlank() || index - 1 !in texts) {
            texts[index - 1] = text
            failures.remove(index - 1)
        }
        texts[index] = ""
    }

    /** With [joinsPrevious], the chunk before [index] keeps its own text and fails only if it has none. */
    fun failed(index: Int, failure: RelayFailure, joinsPrevious: Boolean = false) {
        failures[index] = failure
        if (joinsPrevious && index - 1 !in texts) failures[index - 1] = failure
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
