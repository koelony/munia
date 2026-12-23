package dev.munia.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption

class WaveFileTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun streamsCanonicalPcm16MonoWaveAcrossManyChunks() {
        val wave = WaveFile(folder.root)
        wave.open()
        val chunk = ShortArray(320) { (it * 97 - 15_000).toShort() }
        var peak = 0
        val chunks = 3_000 // 60 s, larger than the old 15 s in-memory buffer
        repeat(chunks) { peak = maxOf(peak, wave.append(chunk, chunk.size)) }
        wave.close()
        wave.finish(chunks * chunk.size)

        val bytes = wave.file.readBytes()
        val data = chunks * chunk.size * 2
        assertEquals(WAVE_HEADER_BYTES + data, bytes.size)
        val header = ByteBuffer.wrap(bytes, 0, WAVE_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
        assertEquals(36 + data, header.getInt(4))
        assertEquals("WAVEfmt ", String(bytes, 8, 8, Charsets.US_ASCII))
        assertEquals(16, header.getInt(16))
        assertEquals(1, header.getShort(20).toInt())
        assertEquals(1, header.getShort(22).toInt())
        assertEquals(SAMPLE_RATE, header.getInt(24))
        assertEquals(BYTES_PER_SECOND, header.getInt(28))
        assertEquals(2, header.getShort(32).toInt())
        assertEquals(16, header.getShort(34).toInt())
        assertEquals("data", String(bytes, 36, 4, Charsets.US_ASCII))
        assertEquals(data, header.getInt(40))
        val first = ByteBuffer.wrap(bytes, WAVE_HEADER_BYTES, 4).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(chunk[0], first.short)
        assertEquals(chunk[1], first.short)
        assertEquals(chunk.maxOf { kotlin.math.abs(it.toInt()) }, peak)
    }

    @Test fun headerForTenMinutesMatchesExpectedSizes() {
        val data = 600L * BYTES_PER_SECOND
        val header = ByteBuffer.wrap(WaveFile.header(data)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(19_200_000, header.getInt(40))
        assertEquals(19_200_036, header.getInt(4))
    }

    @Test fun stoppingBeforeTheNextChunkOpensKeepsTheDeliveredWave() {
        val delivered = WaveFile(folder.root)
        delivered.open()
        delivered.append(shortArrayOf(1, 2), 2)
        val next = delivered.finishChunk(2)
        next.delete()
        assertEquals(WAVE_HEADER_BYTES + 4L, delivered.file.length())
        assertArrayEquals(byteArrayOf(1, 0, 2, 0), delivered.file.readBytes().takeLast(4).toByteArray())
    }

    @Test fun deleteRemovesTheTemporaryFile() {
        val wave = WaveFile(folder.root)
        wave.open()
        wave.append(ShortArray(10), 10)
        wave.delete()
        assertEquals(false, wave.file.exists())
    }

    @Test fun aChunkWrittenToAFullDiskLeavesNoFile() {
        // Opens normally, then fails every write with "No space left on device".
        val fullDisk = File("/dev/full")
        assumeTrue(fullDisk.exists())
        val wave = WaveFile(folder.root)
        Files.createSymbolicLink(wave.file.toPath(), fullDisk.toPath())
        assertFalse(wave.writeChunk(ShortArray(5 * SAMPLE_RATE)))
        assertFalse(Files.exists(wave.file.toPath(), LinkOption.NOFOLLOW_LINKS))
    }

    @Test fun clearRemovesOnlyLeftoverTakes() {
        folder.newFile("take-1.wav")
        folder.newFile("other.txt")
        WaveFile.clear(folder.root)
        assertArrayEquals(arrayOf("other.txt"), folder.root.list())
    }

    @Test fun storageGuardCapsTheTakeToAffordableSeconds() {
        val reserve = WaveFile.STORAGE_RESERVE_BYTES + WAVE_HEADER_BYTES
        assertEquals(600, WaveFile.affordableSeconds(Long.MAX_VALUE, 600))
        assertEquals(30, WaveFile.affordableSeconds(reserve + 30L * BYTES_PER_SECOND + 1, 600))
        assertEquals(0, WaveFile.affordableSeconds(reserve - 1, 600))
    }
    @Test fun cacheCleanupKeepsAudioQueuedByAnotherInputSurface() {
        val stale = folder.newFile("take-old.wav")
        val current = WaveFile(folder.root).file.apply { writeBytes(byteArrayOf(1, 2, 3)) }
        WaveFile.clear(folder.root)
        assertFalse(stale.exists())
        assertTrue(current.exists())
    }

}
