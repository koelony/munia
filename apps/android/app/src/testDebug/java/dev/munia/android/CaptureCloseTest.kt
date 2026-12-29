package dev.munia.android

import android.os.Looper
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
class CaptureCloseTest {
    @Test fun failedPreparationRejectsTheTakeBeforeOpeningAudio() {
        val app = RuntimeEnvironment.getApplication()
        val capture = Capture(app)
        try {
            var result: Result<VoiceRecording>? = null
            capture.start(
                60, Chunker(), { error("Unexpected chunk") }, { _, _ -> error("Unexpected start") },
                {}, preparedStorage = CompletableFuture.completedFuture(false),
            ) { result = it }

            // Wait for the read task to post its result, then deliver the main-thread callback.
            capture.prepareChunkStorage().get(5, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Free up storage space to record.", app.recordingError(checkNotNull(result?.exceptionOrNull())))
            assertFalse(capture.active)
        } finally {
            capture.close()
        }
    }

    @Test fun lateStartAfterCloseLeavesCaptureInactive() {
        val capture = Capture(RuntimeEnvironment.getApplication())
        capture.close()
        capture.start(5, { _, _ -> error("Unexpected start") }, {}, { error("Unexpected result") })
        assertFalse(capture.active)
    }
}
