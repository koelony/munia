package dev.munia.android

import kotlin.math.log10
import kotlin.math.sqrt

/** Voice check for canonical relay WAVs. Keep the thresholds in sync with desktop stt/silence.rs. */
internal data class RelayVoice(
    val durationMs: Int,
    val peakDb: Double,
    val noiseFloorDb: Double,
    val voicedMs: Int,
    /** Only a tenth of the recording is louder than this. */
    val loudDb: Double = peakDb,
) {
    val hasSpeech: Boolean get() = voicedMs >= 200
    /** A window at least this loud counts as voice. */
    val thresholdDb: Double get() = maxOf(MIN_VOICE_DB, noiseFloorDb + 12.0)

    /** Older hosts may return the fine-tune's exact silence echo instead of an empty transcript. */
    fun suppressesCantoneseEcho(text: String): Boolean =
        voicedMs < 500 && text.filter(Char::isLetterOrDigit) in cantoneseSilenceEchoes

    companion object {
        // Keep in sync with desktop stt/hallucination.rs. Longer or different speech is kept.
        private val cantoneseSilenceEchoes = setOf(
            "我哋嘅生活",
            "我哋既生活",
            "我哋嘅生活就係咁樣嘅",
            "我哋嘅生活就係咁样嘅",
            "我哋嘅生活就係噉樣嘅",
            "我哋嘅生活就系咁样嘅",
            "我哋既生活就係咁樣既",
        )
        private const val SILENT_DB = -100.0
        /** Nothing quieter counts as voice, whatever the room. */
        const val MIN_VOICE_DB = -45.0
        const val WINDOW_MS = 20
        const val WINDOW_SAMPLES = SAMPLE_RATE * WINDOW_MS / 1000
        /** Windows ignored at each end: the taps that start and stop a recording. */
        const val EDGE_WINDOWS = 4
        private const val EDGE_SAMPLES = EDGE_WINDOWS * WINDOW_SAMPLES

        fun measure(wave: ByteArray): RelayVoice? {
            val pcmBytes = wave.size - WAVE_HEADER_BYTES
            if (pcmBytes <= 0 || pcmBytes % 2 != 0 || wave.size > RELAY_HOST_MAX_WAV_BYTES) return null
            val header = WaveFile.header(pcmBytes.toLong())
            if (header.indices.any { wave[it] != header[it] }) return null

            val samples = pcmBytes / 2
            val duration = samples * 1000 / SAMPLE_RATE
            val windows = (samples - 2 * EDGE_SAMPLES) / WINDOW_SAMPLES
            val levels = DoubleArray(maxOf(0, windows)) { window ->
                var index = WAVE_HEADER_BYTES + (EDGE_SAMPLES + window * WINDOW_SAMPLES) * 2
                // PCM16 squares fit in Int. Sum in Long and normalize once per window.
                var squares = 0L
                repeat(WINDOW_SAMPLES) {
                    val sample = (wave[index].toInt() and 0xff) or (wave[index + 1].toInt() shl 8)
                    squares += sample * sample
                    index += 2
                }
                levelDb(squares)
            }
            return of(duration, levels)
        }

        /** The level of one window from its sum of squared samples. */
        fun levelDb(squares: Long): Double {
            val rms = sqrt(squares.toDouble() / WINDOW_SAMPLES) / 32768.0
            return if (rms == 0.0) SILENT_DB else maxOf(SILENT_DB, 20.0 * log10(rms))
        }

        /** Judges window levels without the ignored edges. Sorts [levels]. */
        fun of(durationMs: Int, levels: DoubleArray): RelayVoice {
            if (levels.isEmpty()) return RelayVoice(durationMs, SILENT_DB, SILENT_DB, 0)
            levels.sort()
            val floor = RelayVoice(durationMs, levels.last(), levels[levels.size / 10], 0, levels[levels.size * 9 / 10])
            return floor.copy(voicedMs = levels.count { it >= floor.thresholdDb } * WINDOW_MS)
        }
    }
}
