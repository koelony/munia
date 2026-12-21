package dev.munia.android

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RelaySilenceTest {
    @Test fun silenceFinishesBeforeOpeningAConnection() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pcm = ByteArray(BYTES_PER_SECOND * 58 / 100)
        val file = File.createTempFile("relay-silence-", ".wav", context.cacheDir)
        try {
            file.writeBytes(WaveFile.header(pcm.size.toLong()) + pcm)
            val events = mutableListOf<RelayEvent>()
            val done = CountDownLatch(1)
            val unusedDevice = RelayDevice("127.0.0.1:1", "0".repeat(64))
            RelayClient.transcribe(context, unusedDevice, file) {
                events.add(it)
                if (it == RelayEvent.NoSpeech || it is RelayEvent.Failed) done.countDown()
            }
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(RelayEvent.NoSpeech), events)
        } finally {
            file.delete()
        }
    }
}
