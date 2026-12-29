package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], qualifiers = "en")
class RecordingLimitTest {
    private val context get() = org.robolectric.RuntimeEnvironment.getApplication()
    @Test fun matchesDesktopLimitAndSafetyBuffer() {
        assertEquals(600, RECORDING_LIMIT_SECONDS)
        assertEquals(599_750L, stopAfterMillis(RECORDING_LIMIT_SECONDS))
    }

    @Test fun countsDownOnlyDuringTheFinalMinute() {
        assertEquals(null, recordingCountdownSeconds(60_001))
        assertEquals(60, recordingCountdownSeconds(60_000))
        assertEquals(10, recordingCountdownSeconds(9_750))
        assertEquals(1, recordingCountdownSeconds(1))
        assertEquals(null, recordingCountdownSeconds(0))
    }

    @Test fun summaryShowsMinutesAndLimit() {
        val recorded = VoiceRecording(sampleCount = 75 * SAMPLE_RATE, peak = 900, reachedLimit = false, limitSeconds = 600)
        assertEquals("Recorded · 1:15", recorded.summary(context))
        assertEquals(false, recorded.lowInput)
        val limited = VoiceRecording(sampleCount = 599 * SAMPLE_RATE, peak = 10, reachedLimit = true, limitSeconds = 600)
        assertEquals("Recording limit reached · 10:00", limited.summary(context))
        assertEquals(true, limited.lowInput)
    }

    @Test fun meterMapsPeaksOntoDecibelScale() {
        assertEquals(0f, LevelMeter.normalize(0), 0f)
        assertEquals(1f, LevelMeter.normalize(32767), 0.001f)
        assertEquals(0.5f, LevelMeter.normalize(1465), 0.02f)
        assertEquals(0f, LevelMeter.normalize(1), 0f)
    }
}
