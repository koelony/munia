package dev.munia.android

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Run against a signed-in, selected host on the disposable emulator Worker. */
class LocalAccountRelayE2eTest {
    @Test fun selectedHostEnforcesAccountAccess() {
        assumeTrue(BuildConfig.AGENT_TEST_LOGIN && BuildConfig.KOEL_API_URL == "http://10.0.2.2:8787")
        val arguments = InstrumentationRegistry.getArguments()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val device = checkNotNull(selectedAccountRelay(context)) { "Select a local account host first" }
        assertTrue(device.locator.startsWith("https://"))
        arguments.getString("expectedHost")?.let { assertEquals(it, device.hostName) }

        val startCheck = SystemClock.elapsedRealtime()
        val check = awaitResult { RelayClient.check(context, device, retry = false, onEvent = it) }
        val connectMs = SystemClock.elapsedRealtime() - startCheck
        if (arguments.getString("expectDenied") == "true") {
            assertEquals(RelayEvent.Failed(RelayFailure.ACCOUNT_SESSION), check)
            android.util.Log.i("MuniaCloudMatrix", "denied=${connectMs}ms")
            return
        }
        assertTrue("Connection reply: $check", check is RelayEvent.Connected)

        val wave = File(context.cacheDir, "cloud-matrix.wav")
        assertTrue("Place a canonical speech WAV in the app cache as cloud-matrix.wav", wave.isFile)
        val startDictation = SystemClock.elapsedRealtime()
        val reply = awaitResult { RelayClient.transcribe(context, device, wave, keepFile = true, onEvent = it) }
        val dictateMs = SystemClock.elapsedRealtime() - startDictation
        val transcript = reply as? RelayEvent.Transcript ?: error("Dictation reply: $reply")
        assertEquals("Preview transcript", transcript.text.trim())
        android.util.Log.i("MuniaCloudMatrix", "connect=${connectMs}ms dictate=${dictateMs}ms path=${transcript.path}")
    }

    private fun awaitResult(begin: ((RelayEvent) -> Unit) -> Unit): RelayEvent {
        val finished = CountDownLatch(1)
        var reply: RelayEvent? = null
        begin { event ->
            if (event is RelayEvent.Connected || event is RelayEvent.Transcript || event is RelayEvent.Failed) {
                reply = event
                finished.countDown()
            }
        }
        assertTrue("Timed out waiting for Relay", finished.await(40, TimeUnit.SECONDS))
        return checkNotNull(reply)
    }
}
