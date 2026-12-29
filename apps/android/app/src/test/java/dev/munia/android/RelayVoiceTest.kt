package dev.munia.android

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayVoiceTest {
    private fun wave(samples: ShortArray): ByteArray {
        val pcm = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in samples) pcm.putShort(sample)
        return WaveFile.header(pcm.capacity().toLong()) + pcm.array()
    }

    @Test fun fullScaleSamplesAndQuietEdgesKeepExactWindowEnergy() {
        val samples = ShortArray(SAMPLE_RATE)
        // A full negative window is the largest possible sum of squares.
        samples.fill(Short.MIN_VALUE, fromIndex = 3200, toIndex = 12800)
        val voice = checkNotNull(RelayVoice.measure(wave(samples)))
        assertEquals(0.0, voice.peakDb, 0.0)
        assertEquals(-100.0, voice.noiseFloorDb, 0.0)
        assertEquals(600, voice.voicedMs)
        samples.fill(Short.MAX_VALUE, fromIndex = 3200, toIndex = 12800)
        val positive = checkNotNull(RelayVoice.measure(wave(samples)))
        assertEquals(20.0 * kotlin.math.log10(32767.0 / 32768.0), positive.peakDb, 0.0)
        assertEquals(600, positive.voicedMs)
    }

    @Test fun theLoudLevelIsTheTopTenthOfTheWindows() {
        val samples = ShortArray(SAMPLE_RATE) { if (it % 640 < 320) 3277 else 328 }
        val voice = checkNotNull(RelayVoice.measure(wave(samples)))
        assertEquals(-20.0, voice.loudDb, 0.01)
        assertEquals(-40.0, voice.noiseFloorDb, 0.01)
    }

    @Test fun digitalZeroAndLowNoiseAreNotSpeech() {
        val random = Random(3)
        val samples = SAMPLE_RATE * 58 / 100
        val silence = checkNotNull(RelayVoice.measure(wave(ShortArray(samples))))
        assertEquals(580, silence.durationMs)
        assertEquals(-100.0, silence.peakDb, 0.0)
        assertFalse(silence.hasSpeech)
        for (amplitude in listOf(100, 700)) {
            val noise = ShortArray(samples) { random.nextInt(-amplitude, amplitude).toShort() }
            assertFalse(checkNotNull(RelayVoice.measure(wave(noise))).hasSpeech)
        }
    }

    @Test fun aClickInTheMiddleOfHalfASecondDoesNotPass() {
        val samples = ShortArray(SAMPLE_RATE / 2)
        samples.fill(Short.MAX_VALUE, fromIndex = 3950, toIndex = 4050)
        val activity = checkNotNull(RelayVoice.measure(wave(samples)))
        assertEquals(20, activity.voicedMs)
        assertFalse(activity.hasSpeech)
    }

    @Test fun aShortCantoneseWordPasses() {
        // The same 580 ms of synthetic 好 (macOS Sinji) used by the desktop relay test.
        val pcm = checkNotNull(javaClass.getResourceAsStream("/relay-short-cantonese.pcm")).use { it.readBytes() }
        val wave = WaveFile.header(pcm.size.toLong()) + pcm
        val activity = checkNotNull(RelayVoice.measure(wave))
        assertEquals(580, activity.durationMs)
        assertEquals(340, activity.voicedMs)
        assertTrue(activity.hasSpeech)
    }

    @Test fun onlyExactCantoneseEchoesWithLittleVoiceAreSuppressed() {
        val short = RelayVoice(durationMs = 580, peakDb = -15.0, noiseFloorDb = -55.0, voicedMs = 340)
        for (echo in listOf("我哋嘅生活。", "我哋嘅生活，就係咁樣嘅。", "我哋嘅生活就系咁样嘅")) {
            assertTrue(short.suppressesCantoneseEcho(echo))
            assertFalse(short.copy(voicedMs = 500).suppressesCantoneseEcho(echo))
        }
        assertFalse(short.suppressesCantoneseEcho("我哋嘅生活真係唔同咗"))
        assertFalse(short.suppressesCantoneseEcho("好"))
    }

    @Test fun aTruncatedOrNonCanonicalWaveIsNotReportedAsSilence() {
        val wave = wave(ShortArray(SAMPLE_RATE / 2))
        assertNull(RelayVoice.measure(wave.copyOf(wave.size - 2)))
        wave[22] = 2 // stereo
        assertNull(RelayVoice.measure(wave))
    }
}
