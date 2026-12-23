package dev.munia.android

import kotlin.math.log10

/**
 * Ends chunks at pauses while the person keeps speaking (plan `live-dictation`). It judges the
 * chunk with [RelayVoice], the voice check the phone and the host run before recognition, so a
 * chunk that ends here is never discarded as noise.
 */
internal class LivePhrase(private val ready: () -> Boolean) {
    // One level per window of the current chunk. A live chunk never outgrows the normal limit.
    private var levels = DoubleArray(ChunkPolicy.HARD_SECONDS * 1000 / RelayVoice.WINDOW_MS + 1)
    private var windows = 0
    private var squares = 0L
    private var filled = 0

    fun push(buffer: ShortArray, count: Int) {
        for (index in 0 until count) {
            val sample = buffer[index].toInt()
            squares += sample * sample
            if (++filled < RelayVoice.WINDOW_SAMPLES) continue
            if (windows == levels.size) levels = levels.copyOf(windows * 2)
            levels[windows++] = RelayVoice.levelDb(squares)
            squares = 0
            filled = 0
        }
    }

    /** What the voice check will say about the chunk so far. */
    fun voice(): RelayVoice {
        val edge = RelayVoice.EDGE_WINDOWS
        return RelayVoice.of(windows * RelayVoice.WINDOW_MS,
            if (windows > 2 * edge) levels.copyOfRange(edge, windows - edge) else DoubleArray(0))
    }

    /** True at a pause, once the chunk has enough context and voice, while the host is waiting for work. */
    val ended: Boolean get() {
        if (windows < MIN_WINDOWS || quietWindows(SILENCE_DB) < PAUSE_WINDOWS) return false
        val voice = voice()
        return voice.voicedMs >= MIN_VOICED_MS && quietWindows(pauseDb(voice)) == PAUSE_WINDOWS && ready()
    }

    /**
     * True when the last chunk has some sound but too little clear voice to be recognised alone. The voice
     * check would discard a very short word, and the host drops a lone "Thank you." as invented text.
     */
    val tooShortAlone: Boolean get() {
        val voice = voice()
        if (voice.voicedMs >= MIN_VOICED_MS) return false
        val pause = pauseDb(voice)
        return (0 until windows - RelayVoice.EDGE_WINDOWS).count { levels[it] >= pause } >= SOUND_WINDOWS
    }

    /**
     * Starts the next chunk with the end of the pause and returns how many samples that is. The voice
     * check measures the noise floor inside each chunk, so speech alone would fail it.
     */
    fun next(): Int {
        val lead = quietWindows(pauseDb(voice()))
        levels.copyInto(levels, 0, windows - lead, windows)
        windows = lead
        if (lead > 0) return lead * RelayVoice.WINDOW_SAMPLES + filled
        squares = 0
        filled = 0
        return 0
    }

    /**
     * Anything under this is a pause: too quiet for the voice check and for a normal cut. A chunk with hardly
     * any quiet audio has speech as its noise floor, which says nothing about the room.
     */
    private fun pauseDb(voice: RelayVoice) =
        if (voice.noiseFloorDb < SILENCE_DB) minOf(SILENCE_DB, voice.thresholdDb) else RelayVoice.MIN_VOICE_DB

    /** Windows under [db] at the end of the chunk, up to one pause. */
    private fun quietWindows(db: Double): Int {
        var count = 0
        while (count < minOf(PAUSE_WINDOWS, windows) && levels[windows - 1 - count] < db) count++
        return count
    }

    companion object {
        /** Shorter chunks lose punctuation and accuracy: recognition needs the context. */
        private const val MIN_WINDOWS = 8_000 / RelayVoice.WINDOW_MS
        /** Desktop stt/hallucination.rs distrusts some phrases below this much voice (`MAX_VOICED_MS`). */
        private const val MIN_VOICED_MS = 1_500
        private const val PAUSE_WINDOWS = ChunkPolicy.SILENCE_MS / RelayVoice.WINDOW_MS
        /** More than the tap that stops the recording. */
        private const val SOUND_WINDOWS = 3
        private val SILENCE_DB = 20.0 * log10(ChunkPolicy.SILENCE_RMS / 32768.0)
    }
}

/** Live chunks go to a paired device only. Koelony Cloud keeps the longer chunks its limits expect. */
internal fun dictationChunker(live: Boolean, device: RelayDevice, session: RelayDictation): Chunker =
    if (live && !device.isHosted) Chunker(live = LivePhrase(session::idle)) else Chunker()

/** The most recent [capacity] samples of a recording. */
internal class RecentSamples(val capacity: Int) {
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
