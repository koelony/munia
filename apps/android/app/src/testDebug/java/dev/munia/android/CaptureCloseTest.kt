package dev.munia.android

import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CaptureCloseTest {
    @Test fun lateStartAfterCloseLeavesCaptureInactive() {
        val capture = Capture(RuntimeEnvironment.getApplication())
        capture.close()
        capture.start(5, { _, _ -> error("Unexpected start") }, {}, { error("Unexpected result") })
        assertFalse(capture.active)
    }
}
