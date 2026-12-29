package dev.munia.android

import android.content.Context
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors

/**
 * Decides whether a recording goes to the service or the paired device. [SpeechDetector] decides by
 * the sound, so a voice counts in a noisy place and noise alone doesn't. If it can't load or run, or takes
 * too long, the loudness check in [RelayVoice] decides alone, as it did before. A recording is never lost
 * to an error here.
 */
internal object SpeechCheck {
    data class Result(val speech: Boolean, /** Null when loudness decided. */ val heard: SpeechDetector.Heard?, val tookMs: Long)

    private var detector: SpeechDetector? = null
    private val preparing = Executors.newSingleThreadExecutor { Thread(it, "speech-check").apply { priority = Thread.MIN_PRIORITY } }

    /** Loads the detector while the person speaks, and runs it once: Android compiles its loops on first use. */
    fun prepare(context: Context) {
        val app = context.applicationContext
        preparing.execute {
            synchronized(this) {
                if (detector == null) attempt { load(app).listen(ShortArray(SAMPLE_RATE), 0.0) }
            }
        }
    }

    fun check(context: Context, wave: ByteArray, voice: RelayVoice): Result = decide(wave, voice) { load(context) }

    private fun load(context: Context) = detector ?: context.assets.run {
        SpeechDetector(open("$FOLDER/firered_aed_int8.onnx").use { it.readBytes() },
            open("$FOLDER/cmvn.json").use { it.reader().readText() })
    }.also { detector = it }

    /** One recording at a time: the detector and its memory are shared. */
    @Synchronized fun decide(wave: ByteArray, voice: RelayVoice, detector: () -> SpeechDetector): Result {
        val started = SystemClock.elapsedRealtime()
        val heard = attempt {
            detector().listen(samples(wave), voice.loudDb) { SystemClock.elapsedRealtime() - started > LIMIT_MS }
        }
        return Result(heard?.speech ?: voice.hasSpeech, heard, SystemClock.elapsedRealtime() - started)
    }

    private fun attempt(listen: () -> SpeechDetector.Heard?) = try {
        listen()
    } catch (error: Throwable) {
        // Out of memory counts too: the recording is worth more than this check.
        MuniaLog.i("Speech detector unavailable: ${error.javaClass.simpleName}")
        null
    }

    /** The samples of a WAV that [RelayVoice.measure] accepted. */
    fun samples(wave: ByteArray) = ShortArray((wave.size - WAVE_HEADER_BYTES) / 2).also {
        ByteBuffer.wrap(wave, WAVE_HEADER_BYTES, it.size * 2).slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it)
    }

    private const val FOLDER = "speech-detector"
    /** Far more than any recording needs, unless the device is overloaded. */
    private const val LIMIT_MS = 2_000L
}
