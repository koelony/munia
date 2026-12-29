package dev.munia.android

import android.os.Debug
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * What the speech check costs on this device, for the longest recordings that are sent at once. Noise is the
 * worst case, because the detector listens to the end. Read the times with `adb logcat -s MuniaSpeed`.
 */
class SpeechCheckDeviceTest {
    @Test fun aMinuteOfNoise() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val random = Random(3)
        fun noise(seconds: Int) = ByteBuffer.allocate(seconds * BYTES_PER_SECOND).order(ByteOrder.LITTLE_ENDIAN).apply {
            repeat(seconds * SAMPLE_RATE) { putShort(random.nextInt(-2000, 2000).toShort()) }
        }.array().let { WaveFile.header(it.size.toLong()) + it }
        fun used() = Runtime.getRuntime().run { gc(); totalMemory() - freeMemory() } / 1024
        val before = used()
        SpeechCheck.prepare(context)
        Thread.sleep(2_000)
        for (seconds in listOf(2, 2, 2, 2, 2, 20, 20, 20, 2, 2)) {
            val wave = noise(seconds)
            val voice = checkNotNull(RelayVoice.measure(wave))
            val allocated = Debug.getRuntimeStat("art.gc.bytes-allocated").toLong()
            val result = SpeechCheck.check(context, wave, voice)
            val heard = result.heard
            assertNotNull(heard)
            assertFalse(result.speech)
            assertEquals(seconds * 1000, checkNotNull(heard).checkedMs)
            Log.i("MuniaSpeed", "seconds=$seconds check_ms=${result.tookMs} " +
                "allocated_kb=${(Debug.getRuntimeStat("art.gc.bytes-allocated").toLong() - allocated) / 1024}")
        }
        Log.i("MuniaSpeed", "kept_kb=${used() - before}")
    }
}
