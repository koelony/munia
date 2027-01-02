package dev.munia.android

import kotlin.math.log10

/**
 * Ends chunks at pauses while the person keeps speaking (plan `hold-to-talk`). It judges the
 * chunk with [RelayVoice], the voice check the phone and the host run before recognition, so a
 * chunk that ends here is never discarded as noise.
 */
internal class LivePhrase(
    /** Without this a short ending never repeats the chunk before it: Koelony Cloud counts every word. */
    private val joinsEndings: Boolean = true,
    /** Set for a hold whose words settle at pauses. */
    private val settling: Settling? = null,
    private val ready: () -> Boolean,
) {
    /** With [settling], nobody has spoken since the last chunk ended. See [rest]. */
    var resting = false
        private set
    /** While [resting], anything louder than this ends the rest. */
    private var restDb = SILENT_DB
    private var settled = 0
    private var previousPhraseSettled = false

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

    /** The level of every window so far. */
    fun levels(): DoubleArray = levels.copyOf(windows)

    /** What the voice check will say about the chunk so far. */
    fun voice(): RelayVoice {
        val edge = RelayVoice.EDGE_WINDOWS
        return RelayVoice.of(windows * RelayVoice.WINDOW_MS,
            if (windows > 2 * edge) levels.copyOfRange(edge, windows - edge) else DoubleArray(0))
    }

    /** True at a pause where the chunk should end. */
    val ended: Boolean get() = settles() || endsPhrase()

    /** The person stopped for a while, so what they said until now is complete. */
    private fun settles(): Boolean {
        val rule = settling ?: return false
        if (settled == rule.most || windows < rule.pauseWindows) return false
        val voice = voice()
        if (voice.voicedMs < rule.voicedMs) return false
        // In a loud room a pause is as loud as the room. Speech never stays this even for so long.
        val quiet = maxOf(pauseDb(voice), voice.noiseFloorDb + EVEN_DB)
        // A click during the pause is fine. A sound right now can be the next word.
        val sounds = (windows - rule.pauseWindows until windows).filter { levels[it] >= quiet }
        if (sounds.size >= SOUND_WINDOWS || sounds.any { it >= windows - CALM_WINDOWS } || !rule.ready()) return false
        settled++
        restDb = quiet
        return true
    }

    /** At any pause, once the chunk has enough context and voice, while the host is waiting for work. */
    private fun endsPhrase(): Boolean {
        if (windows < MIN_WINDOWS || quietWindows(SILENCE_DB) < PAUSE_WINDOWS) return false
        val voice = voice()
        return voice.voicedMs >= MIN_VOICED_MS && quietWindows(pauseDb(voice)) == PAUSE_WINDOWS && ready()
    }

    /**
     * True when the last chunk has some sound but too little clear voice to be recognised alone. The voice
     * check would discard a very short word, and the host drops a lone "Thank you." as invented text.
     */
    val tooShortAlone: Boolean get() {
        if (!joinsEndings || previousPhraseSettled) return false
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
        val voice = voice()
        previousPhraseSettled = restDb != SILENT_DB
        val pause = maxOf(restDb, pauseDb(voice))
        val lead = quietWindows(pause)
        if (settling != null) {
            resting = true
            // What comes next can be softer than what was said. Waking for a sound in the room costs little.
            restDb = minOf(pause, maxOf(SOFTEST_DB, voice.noiseFloorDb + WAKE_DB))
        }
        levels.copyInto(levels, 0, windows - lead, windows)
        windows = lead
        if (lead > 0) return lead * RelayVoice.WINDOW_SAMPLES + filled
        squares = 0
        filled = 0
        return 0
    }

    /**
     * Takes audio while [resting]. Silence after a chunk belongs to no chunk, so it is neither sent nor transcribed,
     * however long it lasts. Returns how many of the last samples the next chunk starts with once somebody speaks.
     */
    fun rest(buffer: ShortArray, count: Int): Int {
        push(buffer, count)
        if (windows > REST_WINDOWS) {
            levels.copyInto(levels, 0, windows - REST_WINDOWS, windows)
            windows = REST_WINDOWS
        }
        if ((maxOf(0, windows - WAKE_WINDOWS) until windows).count { levels[it] >= restDb } >= SOUND_WINDOWS) {
            resting = false
            restDb = SILENT_DB
        }
        return windows * RelayVoice.WINDOW_SAMPLES + filled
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
        /** How much the level of an empty room moves. */
        private const val EVEN_DB = 8.0
        /** This much above the room ends a rest, and in a very quiet room this level does. */
        private const val WAKE_DB = 6.0
        private const val SOFTEST_DB = -60.0
        private const val CALM_WINDOWS = 100 / RelayVoice.WINDOW_MS
        /** A rest ends when this much audio has [SOUND_WINDOWS] in it. */
        private const val WAKE_WINDOWS = 200 / RelayVoice.WINDOW_MS
        /** Kept from a rest: what ended it, and 300 ms from before. The first sound of a word is often soft. */
        private const val REST_WINDOWS = WAKE_WINDOWS + ChunkPolicy.SILENCE_MS / RelayVoice.WINDOW_MS
        private const val SILENT_DB = -100.0
    }
}

internal const val HOLD_PAUSE_MS = 900

/**
 * When a pause in a hold completes what was said before it (plan `hold-to-talk`). The chunk ends there. Its own
 * transcript replaces its drafts once, and nothing said later changes it.
 */
internal class Settling(
    /** Leave breathing room between words before finalising a phrase. */
    pauseMs: Int = HOLD_PAUSE_MS,
    /** Enough voice for a short reply, beyond the voice check's 200 ms minimum. */
    val voicedMs: Int = 300,
    /** Koelony Cloud takes the receipts of 128 chunks. This leaves room for the long ones of ten minutes. */
    val most: Int = 90,
    /** Asked last, when everything else fits. */
    val ready: () -> Boolean,
) {
    val pauseWindows = pauseMs / RelayVoice.WINDOW_MS
}

/**
 * Chunks for a hold (plan `hold-to-talk`). A chunk stays open, so its live text can improve, until a longer pause
 * settles it or, on a paired device, until recognising it again costs too much. Koelony Cloud gets the audio once and
 * paces its own drafts, so there a long chunk is no reason to cut a sentence. While it has no live text, its chunks
 * end only where those of any other recording do.
 */
internal fun holdChunker(device: RelayDevice, session: RelayDictation, quick: QuickText, live: LiveHold? = null): Chunker {
    val ready = { session.idle && (!device.isHosted || live?.streaming == true) }
    return Chunker(live = LivePhrase(joinsEndings = !device.isHosted, Settling(ready = ready)) {
        !device.isHosted && ready() && quick.prefersPhrases
    })
}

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
        val samples = ShortArray(count)
        if (count == 0) return samples
        val from = ((written - count) % capacity).toInt()
        val first = minOf(count, capacity - from)
        ring.copyInto(samples, 0, from, from + first)
        ring.copyInto(samples, first, 0, count - first)
        return samples
    }
}
