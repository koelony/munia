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

internal fun Context.canRecord() =
    checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

internal data class VoiceRecording(
    val sampleCount: Int,
    val peak: Int,
    val reachedLimit: Boolean,
    val limitSeconds: Int,
    /** The finished WAV. Whoever receives the recording owns it and must delete it. */
    val file: java.io.File? = null,
) {
    val milliseconds: Int get() = (sampleCount * 1000L / SAMPLE_RATE).toInt()
    val lowInput: Boolean get() = peak < LOW_INPUT_PEAK

    /** The first line shown after a take, such as "Recorded · 0:18". */
    val summary: String get() = if (reachedLimit) "Recording limit reached · ${clock(limitSeconds)}"
        else "Recorded · ${clock((milliseconds + 500) / 1000)}"
}

/** Below about -60 dBFS for the whole take, which usually means a muted or missing microphone. */
internal const val LOW_INPUT_PEAK = 32

internal fun clock(seconds: Int) = String.format(java.util.Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)

/**
 * Matches the desktop Auto recording limit (`RECOMMENDED_MAX_SECONDS` in
 * `apps/desktop/src-tauri/src/stt/capabilities.rs`). Android has no custom limit setting, so the
 * desktop 720 s hard maximum is never reachable here.
 */
internal const val RECORDING_LIMIT_SECONDS = 600

/** Desktop `recording_deadline.rs` stops this long before the nominal limit. */
internal const val DEADLINE_SAFETY_MS = 250L

/** One-off notices before the deadline, as in desktop `drive_recording_deadline`. */
internal fun deadlineWarnings(limitSeconds: Int): List<Int> =
    (if (limitSeconds >= 300) listOf(60, 10) else listOf(10)).filter { it < limitSeconds }

/** Time from the first captured sample until the automatic stop. */
internal fun stopAfterMillis(limitSeconds: Int): Long = limitSeconds * 1000L - DEADLINE_SAFETY_MS

private const val CHUNK = 320

/** Owns one foreground capture. All public methods and callbacks run on the main thread. */
internal class Capture(context: Context) {
    private val context = context.applicationContext
    private class Take(val file: WaveFile) {
        @Volatile var stopped = false
        @Volatile var discarded = false
    }

    private val directory = WaveFile.directory(context)
    private val main = Handler(Looper.getMainLooper())
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var current: Take? = null
    val active get() = current != null

    init {
        // A previous process may have died mid-take; nothing outlives one recording.
        worker.execute { WaveFile.clear(directory) }
    }

    /**
     * Starts recording into a private cache file for at most [limitSeconds], or less when storage is
     * short. [onStarted] receives the elapsed-realtime start and the take's effective limit.
     * [onResult] runs once the file is complete. The recording's [VoiceRecording.file] then belongs
     * to the caller; Capture deletes it itself on failure, on cancel, or when the result has no
     * receiver.
     */
    fun start(
        limitSeconds: Int,
        onStarted: (startedAt: Long, limitSeconds: Int) -> Unit,
        onLevel: (peak: Int) -> Unit,
        onResult: (Result<VoiceRecording>) -> Unit,
    ) {
        if (active) return
        val take = Take(WaveFile(directory))
        current = take
        worker.execute {
            val result = runCatching { read(take, limitSeconds, onStarted, onLevel) }
            if (result.isFailure) take.file.delete()
            main.post {
                if (current === take) {
                    current = null
                    onResult(result)
                } else if (result.isSuccess) {
                    worker.execute { take.file.delete() }
                }
            }
        }
    }

    fun stop() {
        current?.stopped = true
    }

    fun discard() {
        current?.let {
            it.discarded = true
            it.stopped = true
        }
        current = null
    }

    fun close() {
        discard()
        worker.shutdown()
    }

    @Suppress("MissingPermission")
    private fun read(take: Take, requestedSeconds: Int, onStarted: (Long, Int) -> Unit, onLevel: (Int) -> Unit): VoiceRecording {
        val limitSeconds = WaveFile.affordableSeconds(context, directory, requestedSeconds.coerceAtMost(RECORDING_LIMIT_SECONDS))
        check(limitSeconds >= MIN_RECORDING_SECONDS) { "Free up storage space to record." }
        val channel = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, channel, encoding)
        check(minimum > 0) { "16 kHz microphone input is unavailable." }
        val audio = AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, channel, encoding, maxOf(minimum, CHUNK * 8))
        val chunk = ShortArray(CHUNK)
        val maxSamples = (stopAfterMillis(limitSeconds) * SAMPLE_RATE / 1000).toInt()
        var count = 0
        var peak = 0
        var windowPeak = 0
        var windowSamples = 0
        val reachedLimit: Boolean
        try {
            check(audio.state == AudioRecord.STATE_INITIALIZED) { "Could not open the microphone." }
            take.file.open()
            audio.startRecording()
            check(audio.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Could not start recording." }
            val startedAt = SystemClock.elapsedRealtime()
            val stopAt = startedAt + stopAfterMillis(limitSeconds)
            main.post { if (current === take && !take.stopped) onStarted(startedAt, limitSeconds) }
            while (!take.stopped && count < maxSamples && SystemClock.elapsedRealtime() < stopAt) {
                val n = audio.read(chunk, 0, minOf(CHUNK, maxSamples - count), AudioRecord.READ_NON_BLOCKING)
                check(n >= 0) { "The microphone was interrupted." }
                if (n == 0) {
                    SystemClock.sleep(5)
                    continue
                }
                val chunkPeak = take.file.append(chunk, n)
                peak = maxOf(peak, chunkPeak)
                windowPeak = maxOf(windowPeak, chunkPeak)
                windowSamples += n
                count += n
                if (windowSamples >= LEVEL_WINDOW_SAMPLES) {
                    val level = windowPeak
                    main.post { if (current === take) onLevel(level) }
                    windowPeak = 0
                    windowSamples = 0
                }
            }
            reachedLimit = !take.stopped
        } finally {
            audio.release()
            take.file.close()
        }
        if (take.discarded) throw CancellationException()
        check(count > 0) { "No audio samples were captured." }
        take.file.finish(count)
        return VoiceRecording(count, peak, reachedLimit, limitSeconds, take.file.file)
    }

    private class CancellationException : RuntimeException("Recording cancelled.")

    private companion object {
        const val MIN_RECORDING_SECONDS = 5
        /** About 12 meter updates per second. */
        const val LEVEL_WINDOW_SAMPLES = SAMPLE_RATE / 12
    }
}
