package dev.munia.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.min

internal fun Context.canRecord() =
    checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

internal data class VoiceRecording(val wav: ByteArray, val sampleCount: Int, val peak: Int, val reachedLimit: Boolean) {
    val milliseconds: Int get() = sampleCount * 1000 / RATE
}

internal const val MAX_RECORDING_SECONDS = 15
private const val RATE = 16_000
private const val CHUNK = 320

/** Owns one foreground capture. All public methods and callbacks run on the main thread. */
internal class Capture {
    private class Take {
        @Volatile var stopped = false
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var current: Take? = null
    val active get() = current != null

    fun start(onStarted: (deadline: Long) -> Unit, onResult: (Result<VoiceRecording>) -> Unit) {
        if (active) return
        val take = Take()
        current = take
        worker.execute {
            val result = runCatching { read(take, onStarted) }
            main.post {
                if (current === take) {
                    current = null
                    onResult(result)
                }
            }
        }
    }

    fun stop() {
        current?.stopped = true
    }

    fun discard() {
        stop()
        current = null
    }

    fun close() {
        discard()
        worker.shutdown()
    }

    @Suppress("MissingPermission")
    private fun read(take: Take, onStarted: (deadline: Long) -> Unit): VoiceRecording {
        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(RATE, channel, encoding)
        check(minimum > 0) { "16 kHz microphone input is unavailable." }
        val audio = AudioRecord(MediaRecorder.AudioSource.MIC, RATE, channel, encoding, maxOf(minimum, CHUNK * 8))
        val samples = ShortArray(RATE * MAX_RECORDING_SECONDS)
        var count = 0
        val reachedLimit: Boolean
        try {
            check(audio.state == AudioRecord.STATE_INITIALIZED) { "Could not open the microphone." }
            audio.startRecording()
            check(audio.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Could not start recording." }
            val deadline = SystemClock.elapsedRealtime() + MAX_RECORDING_SECONDS * 1000
            main.post { if (current === take && !take.stopped) onStarted(deadline) }
            while (!take.stopped && count < samples.size && SystemClock.elapsedRealtime() < deadline) {
                val n = audio.read(samples, count, min(CHUNK, samples.size - count), AudioRecord.READ_NON_BLOCKING)
                check(n >= 0) { "The microphone was interrupted." }
                if (n == 0) SystemClock.sleep(5)
                count += n
            }
            reachedLimit = count == samples.size || SystemClock.elapsedRealtime() >= deadline
        } finally {
            audio.release()
        }
        check(count > 0) { "No audio samples were captured." }
        return toWave(samples, count, reachedLimit)
    }
}

private fun toWave(samples: ShortArray, count: Int, reachedLimit: Boolean): VoiceRecording {
    val size = count * 2
    val bytes = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
    bytes.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + size)
    bytes.put("WAVEfmt ".toByteArray(Charsets.US_ASCII)).putInt(16)
    bytes.putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
    bytes.put("data".toByteArray(Charsets.US_ASCII)).putInt(size)
    var peak = 0
    for (index in 0 until count) {
        val sample = samples[index]
        bytes.putShort(sample)
        peak = maxOf(peak, abs(sample.toInt()))
    }
    return VoiceRecording(bytes.array(), count, peak, reachedLimit)
}
