package dev.munia.android

/**
 * One bubble recording, including pauses across Relay chunk boundaries. Count captured audio
 * rather than wall time so a slow microphone start or a stalled read cannot end a take.
 */
internal class BubbleAutoStop {
    private companion object {
        const val PAUSE_MS = 4_000
        const val QUIET_DB = -54.0
        const val MAX_ROOM_DB = -36.0
        const val RISE_DB = 6.0
    }

    private val levels = DoubleArray(PAUSE_MS / RelayVoice.WINDOW_MS)
    private var next = 0
    private var full = false
    private var samples = 0
    private var squares = 0L

    fun feed(buffer: ShortArray, count: Int) {
        for (index in 0 until count) {
            val sample = buffer[index].toInt()
            squares += sample * sample
            if (++samples == RelayVoice.WINDOW_SAMPLES) {
                levels[next++] = RelayVoice.levelDb(squares)
                samples = 0
                squares = 0
                if (next == levels.size) {
                    next = 0
                    full = true
                }
            }
        }
    }

    /**
     * Treat a quiet room or a steady low background as a pause. Keep any rise of 6 dB above
     * the room, even a brief word. Err towards keeping the mic open in louder surroundings.
     * The normal speech check still decides whether to transcribe the finished take.
     */
    val finished: Boolean get() {
        if (!full) return false
        val high = levels.max()
        if (high < QUIET_DB) return true
        if (high >= MAX_ROOM_DB) return false
        // Compare with the quietest tenth, as in RelayVoice, without sorting the ring.
        return levels.count { it <= high - RISE_DB } < levels.size / 10
    }
}
