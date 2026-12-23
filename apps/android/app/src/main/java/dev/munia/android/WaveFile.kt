package dev.munia.android

import android.content.Context
import android.os.storage.StorageManager
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

internal const val SAMPLE_RATE = 16_000
internal const val BYTES_PER_SECOND = SAMPLE_RATE * 2
internal const val WAVE_HEADER_BYTES = 44

/**
 * Streams one 16 kHz mono PCM16 LE recording to a canonical WAV file in app-private cache, so a
 * ten-minute take (about 19 MiB) never sits in memory. The header is written with zero sizes and
 * patched by [finish].
 */
internal class WaveFile(directory: File) {
    val file = File(directory, "$processPrefix${System.nanoTime()}.wav")
    private var output: BufferedOutputStream? = null
    private val bytes = ByteBuffer.allocate(CHUNK_BYTES).order(ByteOrder.LITTLE_ENDIAN)

    fun open() {
        file.parentFile?.mkdirs()
        output = BufferedOutputStream(FileOutputStream(file), 64 * 1024).apply { write(header(0)) }
    }

    /** Appends [count] samples and returns their absolute peak. */
    fun append(samples: ShortArray, count: Int): Int {
        val stream = checkNotNull(output)
        var peak = 0
        var index = 0
        while (index < count) {
            bytes.clear()
            while (index < count && bytes.remaining() >= 2) {
                val sample = samples[index++]
                bytes.putShort(sample)
                peak = maxOf(peak, abs(sample.toInt()))
            }
            stream.write(bytes.array(), 0, bytes.position())
        }
        return peak
    }

    fun close() {
        output?.close()
        output = null
    }

    /** Writes the final RIFF and data sizes once all [sampleCount] samples are on disk. */
    fun finish(sampleCount: Int) {
        val data = sampleCount.toLong() * 2
        check(file.length() == WAVE_HEADER_BYTES + data) { "The recording file is incomplete." }
        RandomAccessFile(file, "rw").use { it.write(header(data)) }
    }

    /** Finalizes the receiver's chunk and returns the capture's next, unopened file. */
    fun finishChunk(samples: Int): WaveFile {
        close()
        finish(samples)
        return WaveFile(checkNotNull(file.parentFile))
    }

    /** Writes and finishes a whole chunk. Returns false and leaves no file if that fails, as on a full disk. */
    fun writeChunk(samples: ShortArray): Boolean {
        val written = runCatching {
            open()
            append(samples, samples.size)
            finishChunk(samples.size)
        }.isSuccess
        if (!written) {
            // Closing writes what is still buffered, so it can fail in the same way.
            runCatching { close() }
            file.delete()
        }
        return written
    }

    fun delete() {
        close()
        file.delete()
    }

    companion object {
        private const val CHUNK_BYTES = 4096
        private val processPrefix = "take-${System.nanoTime()}-"
        /** Leaves room for the OS and other apps after the take is fully written. */
        internal const val STORAGE_RESERVE_BYTES = 64L * 1024 * 1024

        fun directory(context: Context) = File(context.cacheDir, "voice")

        fun clear(directory: File) {
            directory.listFiles { file ->
                file.name.startsWith("take-") && !file.name.startsWith(processPrefix)
            }?.forEach(File::delete)
        }

        /** Whole seconds of PCM that fit beside [STORAGE_RESERVE_BYTES], capped at [limitSeconds]. */
        fun affordableSeconds(context: Context, directory: File, limitSeconds: Int): Int {
            directory.mkdirs()
            val storage = context.getSystemService(StorageManager::class.java)
            // Counts cache the system may clear, as Android recommends over File.getUsableSpace.
            val usable = runCatching { storage.getAllocatableBytes(storage.getUuidForPath(directory)) }
                .getOrDefault(0L)
            return affordableSeconds(usable, limitSeconds)
        }

        fun affordableSeconds(usableBytes: Long, limitSeconds: Int): Int {
            val spare = usableBytes - STORAGE_RESERVE_BYTES - WAVE_HEADER_BYTES
            return (spare / BYTES_PER_SECOND).coerceIn(0, limitSeconds.toLong()).toInt()
        }

        fun header(dataBytes: Long): ByteArray {
            require(dataBytes in 0..(0xFFFF_FFFFL - 36)) { "WAV data is too large." }
            return ByteBuffer.allocate(WAVE_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII)).putInt((36 + dataBytes).toInt())
                put("WAVEfmt ".toByteArray(Charsets.US_ASCII)).putInt(16)
                putShort(1).putShort(1).putInt(SAMPLE_RATE).putInt(BYTES_PER_SECOND).putShort(2).putShort(16)
                put("data".toByteArray(Charsets.US_ASCII)).putInt(dataBytes.toInt())
            }.array()
        }
    }
}
