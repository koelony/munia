package dev.munia.android

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Set MUNIA_BENCH_VOICE=1 and run :app:testDebugUnitTest --tests '*RelayVoiceBenchmark' --rerun. */
class RelayVoiceBenchmark {
    @Test fun measureCanonicalWav() {
        assumeTrue(System.getenv("MUNIA_BENCH_VOICE") == "1")
        for (seconds in listOf(1, 10, 30)) {
            val random = Random(42)
            val pcm = ByteBuffer.allocate(SAMPLE_RATE * seconds * 2).order(ByteOrder.LITTLE_ENDIAN)
            repeat(SAMPLE_RATE * seconds) { i ->
                val signal = i % SAMPLE_RATE in 3200 until 12800
                pcm.putShort(if (signal) random.nextInt(-16000, 16000).toShort() else 0)
            }
            val data = WaveFile.header(pcm.capacity().toLong()) + pcm.array()
            val expected = checkNotNull(RelayVoice.measure(data))
            check(expected.voicedMs == seconds * 600)
            repeat(300) { check(RelayVoice.measure(data) == expected) }
            repeat(100) {
                val start = System.nanoTime()
                repeat(10) { check(RelayVoice.measure(data) == expected) }
                val ms = (System.nanoTime() - start) / 10_000_000.0
                println("sample voice${seconds}s $ms")
            }
        }
    }
}
