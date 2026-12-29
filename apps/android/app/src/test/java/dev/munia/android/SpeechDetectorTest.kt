package dev.munia.android

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class SpeechDetectorTest {
    private fun resource(name: String) = checkNotNull(javaClass.getResourceAsStream("/$name")) { name }.use { it.readBytes() }
    private val detector by lazy { SpeechDetector(resource("firered_aed_int8.onnx"), resource("cmvn.json").decodeToString()) }
    /** Desktop's recordings may have other chunks before their samples. */
    private fun samples(name: String): ShortArray {
        val file = ByteBuffer.wrap(resource(name)).order(ByteOrder.LITTLE_ENDIAN).position(12) as ByteBuffer
        while (true) {
            val data = file.getInt() == 0x61746164 // "data"
            val size = file.getInt()
            if (data) return ShortArray(size / 2).also { file.asShortBuffer().get(it) }
            file.position(file.position() + size + size % 2)
        }
    }

    private fun wave(samples: ShortArray): ByteArray {
        val pcm = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in samples) pcm.putShort(sample)
        return WaveFile.header(pcm.capacity().toLong()) + pcm.array()
    }

    private fun ShortArray.louder(db: Double) = ShortArray(size) { (this[it] * 10.0.pow(db / 20)).toInt().toShort() }
    private fun ShortArray.listen() = checkNotNull(detector.listen(this, checkNotNull(RelayVoice.measure(wave(this))).loudDb))

    /** The recording, a second into six seconds of steady noise. */
    private fun inNoise(speech: ShortArray, noise: Int): ShortArray {
        val random = Random(5)
        return ShortArray(6 * SAMPLE_RATE) {
            (random.nextInt(-noise, noise + 1) + (speech.getOrNull(it - SAMPLE_RATE) ?: 0)).coerceIn(-32768, 32767).toShort()
        }
    }

    /** Values that desktop's detector gave for the same recordings, from its reference.json. */
    @Test fun givesTheSameProbabilitiesAsDesktop() {
        val expected = mapOf(
            "nonspeech_ambient.wav" to listOf(0.006639, 0.004583, 0.222142),
            "nonspeech_instrumental.wav" to listOf(0.061088, 0.542112, 0.993081),
            "speech_en.wav" to listOf(0.998127, 0.001493, 0.008234),
            "speech_yue.wav" to listOf(0.999097, 0.002376, 0.008698),
        )
        val frames = mapOf("nonspeech_ambient.wav" to 148, "nonspeech_instrumental.wav" to 148, "speech_en.wav" to 82, "speech_yue.wav" to 118)
        for ((name, highest) in expected) {
            val probabilities = detector.probabilities(samples(name))
            assertEquals(name, frames[name], probabilities.size)
            for (kind in 0..2) assertEquals("$name $kind", highest[kind], probabilities.maxOf { it[kind] }.toDouble(), 0.01)
        }
    }

    @Test fun hearsSpeechAndNotOtherSounds() {
        assertTrue(samples("speech_en.wav").listen().speech)
        assertTrue(samples("speech_yue.wav").listen().speech)
        assertFalse(samples("nonspeech_ambient.wav").listen().speech)
        assertFalse(samples("nonspeech_instrumental.wav").listen().speech)
    }

    @Test fun hearsAVoiceThatTheLoudnessCheckMisses() {
        val speech = samples("speech_yue.wav")
        val soft = speech.louder(-35.0)
        assertFalse(checkNotNull(RelayVoice.measure(wave(soft))).hasSpeech)
        assertTrue(soft.listen().speech)
        val noisy = inNoise(speech.louder(-12.0), 3000)
        assertFalse(checkNotNull(RelayVoice.measure(wave(noisy))).hasSpeech)
        assertTrue(noisy.listen().speech)
    }

    @Test fun ignoresSoundsThatTheLoudnessCheckTakesForSpeech() {
        val random = Random(9)
        // Bursts of hiss, like an extractor fan or a bus door.
        val bursts = ShortArray(4 * SAMPLE_RATE) { if (it / 4000 % 3 == 0) random.nextInt(-9000, 9000).toShort() else random.nextInt(-60, 60).toShort() }
        assertTrue(checkNotNull(RelayVoice.measure(wave(bursts))).hasSpeech)
        assertFalse(bursts.listen().speech)
    }

    @Test fun stopsAtTheFirstPartWithSpeechAndFindsLateSpeech() {
        val speech = samples("speech_en.wav")
        val early = ShortArray(20 * SAMPLE_RATE).also { speech.copyInto(it, SAMPLE_RATE) }.listen()
        assertTrue(early.speech)
        assertEquals(2000, early.checkedMs)
        // Across the end of the first part, just before it and near the end of the recording.
        for (start in listOf(SAMPLE_RATE + 9000, 2 * SAMPLE_RATE - 1000, 18 * SAMPLE_RATE)) {
            assertTrue(ShortArray(20 * SAMPLE_RATE).also { speech.copyInto(it, start) }.listen().speech)
        }
    }

    @Test fun givesUpOnlyWithoutAnAnswer() {
        val silence = ShortArray(20 * SAMPLE_RATE)
        var parts = 0
        assertNull(detector.listen(silence, 0.0) { ++parts == 3 })
        assertEquals(3, parts)
        assertTrue(checkNotNull(detector.listen(samples("speech_en.wav"), 0.0) { true }).speech)
        assertFalse(checkNotNull(detector.listen(ShortArray(SAMPLE_RATE), 0.0) { true }).speech)
    }

    @Test fun shortOrEmptyRecordingsHaveNoSpeech() {
        for (size in listOf(0, 1, 399, 400, 1600)) assertFalse(checkNotNull(detector.listen(ShortArray(size), -100.0)).speech)
        assertFalse(ShortArray(3 * SAMPLE_RATE).listen().speech)
    }

    @Test fun aSingleFrameIsNotSpeechAndABreakStartsAgain() {
        fun run(vararg speech: Double) = SpeechDetector.longestSpeech(Array(speech.size) { floatArrayOf(speech[it].toFloat(), 0.1f, 0.1f) })
        assertEquals(0, run(*DoubleArray(20) { 0.79 }))
        assertEquals(20, run(*DoubleArray(20) { 0.81 }))
        assertEquals(0, run(*DoubleArray(20) { if (it == 9) 1.0 else 0.0 }))
        val singing = Array(20) { floatArrayOf(0.85f, 0.9f, 0f) }
        assertEquals(0, SpeechDetector.longestSpeech(singing))
        val overMusic = Array(20) { floatArrayOf(0.85f, 0.1f, 0.99f) }
        assertEquals(20, SpeechDetector.longestSpeech(overMusic))
    }

    @Test fun otherFilesAreRefused() {
        val model = resource("firered_aed_int8.onnx")
        for (bad in listOf(ByteArray(0), model.copyOf(1000), model.copyOf(model.size / 2), ByteArray(5000) { 7 })) {
            assertTrue(runCatching { SpeechDetector(bad, resource("cmvn.json").decodeToString()) }.isFailure)
        }
        assertTrue(runCatching { SpeechDetector(model, "{}") }.isFailure)
    }

    /**
     * Set MUNIA_BENCH_SPEECH to a folder of canonical WAVs. Writes speech.csv there: the loudness check, the
     * detector and its time for each, then every frame's probabilities for files whose name starts with "p-".
     */
    @Test fun measureRecordings() {
        val folder = System.getenv("MUNIA_BENCH_SPEECH")
        assumeTrue(folder != null)
        val lines = File(checkNotNull(folder)).listFiles { file -> file.extension == "wav" }.orEmpty().sorted().map { file ->
            val bytes = file.readBytes()
            val voice = checkNotNull(RelayVoice.measure(bytes))
            val samples = SpeechCheck.samples(bytes)
            repeat(if (file.name.startsWith("p-")) 5 else 0) { detector.listen(samples, voice.loudDb) }
            val started = System.nanoTime()
            val heard = checkNotNull(detector.listen(samples, voice.loudDb))
            val took = (System.nanoTime() - started) / 1e6
            if (file.name.startsWith("p-")) File(folder, file.name + ".csv").writeText(
                detector.probabilities(samples).joinToString("\n") { it.joinToString(",") })
            "${file.nameWithoutExtension},${voice.hasSpeech},${heard.speech},${heard.longestMs},${heard.checkedMs},$took"
        }
        File(folder, "speech.csv").writeText(lines.joinToString("\n"))
    }
}
