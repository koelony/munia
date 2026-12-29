package dev.munia.android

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
