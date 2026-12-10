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

    @Test fun summaryShowsMinutesAndLimit() {
        val recorded = VoiceRecording(sampleCount = 75 * SAMPLE_RATE, peak = 900, reachedLimit = false, limitSeconds = 600)
        assertEquals("Recorded · 1:15", recorded.summary)
        assertEquals(false, recorded.lowInput)
        val limited = VoiceRecording(sampleCount = 599 * SAMPLE_RATE, peak = 10, reachedLimit = true, limitSeconds = 600)
        assertEquals("Recording limit reached · 10:00", limited.summary)
        assertEquals(true, limited.lowInput)
    }

    @Test fun meterMapsPeaksOntoDecibelScale() {
        assertEquals(0f, LevelMeter.normalize(0), 0f)
        assertEquals(1f, LevelMeter.normalize(32767), 0.001f)
        assertEquals(0.5f, LevelMeter.normalize(1465), 0.02f)
        assertEquals(0f, LevelMeter.normalize(1), 0f)
    }
}
