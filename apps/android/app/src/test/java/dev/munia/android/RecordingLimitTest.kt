package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingLimitTest {
    @Test fun matchesDesktopAutoLimitAndSafetyBuffer() {
        assertEquals(600, RECORDING_LIMIT_SECONDS)
        assertEquals(599_750L, stopAfterMillis(RECORDING_LIMIT_SECONDS))
    }

    @Test fun warnsLikeDesktopDeadline() {
        assertEquals(listOf(60, 10), deadlineWarnings(600))
        assertEquals(listOf(60, 10), deadlineWarnings(300))
        assertEquals(listOf(10), deadlineWarnings(299))
        assertEquals(emptyList<Int>(), deadlineWarnings(10))
    }

    @Test fun statusShowsMinutesAndLimit() {
        val recorded = VoiceRecording(sampleCount = 75 * SAMPLE_RATE, peak = 900, reachedLimit = false, limitSeconds = 600)
        assertEquals("Recorded · 1:15. Pending.", recorded.status("Pending."))
        val limited = VoiceRecording(sampleCount = 599 * SAMPLE_RATE, peak = 10, reachedLimit = true, limitSeconds = 600)
        assertEquals("Recording limit reached · 10:00 · very low input. Pending.", limited.status("Pending."))
    }
}
