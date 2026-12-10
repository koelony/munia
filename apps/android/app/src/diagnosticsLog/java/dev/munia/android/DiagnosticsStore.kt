package dev.munia.android

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.UUID

/**
 * Called from one worker. Share only a snapshot, so a receiver never opens a log segment
 * that is being written or rotated. Segments, the snapshot and its staging file each fit under
 * the same limit, so even replacing a snapshot stays under 4.5 MiB.
 */
internal class DiagnosticsStore(
    private val directory: File,
    private val version: String,
    private val now: () -> Long = System::currentTimeMillis,
    private val logLimit: Long = 1536L * 1024,
    private val segmentLimit: Long = 128L * 1024,
) {
    private val shareDir = File(directory, "share")
    // Kept outside the provider root while writing.
    private val staging = File(directory, "snapshot.tmp")
    private var nextAgeCheck = Long.MIN_VALUE

    fun pruneExpired() {
        prune(now(), checkAge = true)
    }

    fun append(timestamp: Long, message: String) {
        val whenWritten = now()
        if (timestamp < whenWritten - RETENTION_MS) return
        val event = DiagnosticsEvents.forFile(message)
        val line = (Instant.ofEpochMilli(timestamp).toString() + " Munia " + version + " " + event + "\n").encodeToByteArray()
        if (line.size > logLimit) return
        directory.mkdirs()
        val hour = timestamp / HOUR_MS
        val existing = prune(whenWritten, reserve = line.size.toLong()).lastOrNull { it.hour == hour }
        val file = when {
            existing == null -> File(directory, "$hour-0.log")
            existing.file.length() + line.size <= segmentLimit -> existing.file
            else -> File(directory, "$hour-" + (existing.part + 1) + ".log")
        }
        file.appendBytes(line)
    }

    fun snapshot(): File? {
        val time = now()
        val segments = prune(time, checkAge = true)
        if (segments.isEmpty()) return null
        shareDir.mkdirs()
        val oldestTimestamp = time - RETENTION_MS
        staging.bufferedWriter().use { writer ->
            segments.forEach { segment ->
                segment.file.useLines { lines ->
                    lines.forEach { line ->
                        if (isRecent(line, oldestTimestamp)) {
                            writer.write(line)
                            writer.newLine()
                        }
                    }
                }
            }
        }
        if (staging.length() == 0L) {
            staging.delete()
            return null
        }
        // An earlier recipient's URI must never point to a later export.
        deleteFiles(exports())
        val export = File(shareDir, "munia-diagnostics-" + UUID.randomUUID() + ".log")
        Files.move(staging.toPath(), export.toPath(), StandardCopyOption.ATOMIC_MOVE)
        return export
    }

    fun clear() = deleteFiles(segments().map(Segment::file) + exports() + staging)

    private fun deleteFiles(files: List<File>) {
        check(files.filter { it.exists() && !it.delete() }.isEmpty()) { "Diagnostics files could not be removed" }
    }

    private fun exports() = shareDir.listFiles().orEmpty().toList()

    private data class Segment(val file: File, val hour: Long, val part: Int)

    private fun segments(): List<Segment> = directory.listFiles().orEmpty().mapNotNull { file ->
        val parts = SEGMENT_NAME.matchEntire(file.name)?.groupValues ?: return@mapNotNull null
        Segment(file, parts[1].toLong(), parts[2].toInt())
    }.sortedWith(compareBy(Segment::hour, Segment::part))

    private fun isRecent(line: String, cutoff: Long): Boolean =
        runCatching { Instant.parse(line.substringBefore(' ')).toEpochMilli() >= cutoff }.getOrDefault(false)

    private fun prune(
        time: Long,
        reserve: Long = 0,
        checkAge: Boolean = time >= nextAgeCheck,
    ): List<Segment> {
        val cutoff = time - RETENTION_MS
        val segments = segments()
        if (checkAge) {
            deleteFiles(exports().filter { export ->
                export.length() > logLimit || export.lastModified() <= time - HOUR_MS ||
                    export.useLines { lines -> lines.any { !isRecent(it, cutoff) } }
            } + staging)
            // Only the hour that straddles the cutoff needs line-by-line pruning.
            for (segment in segments) {
                val start = segment.hour * HOUR_MS
                if (start < cutoff && cutoff < start + HOUR_MS) {
                    val lines = segment.file.readLines()
                    val kept = lines.filter { isRecent(it, cutoff) }
                    if (kept.isEmpty()) deleteFiles(listOf(segment.file))
                    else if (kept.size != lines.size) segment.file.writeText(kept.joinToString("\n", postfix = "\n"))
                }
            }
            nextAgeCheck = time + AGE_CHECK_MS
        }
        var size = reserve + segments.sumOf { it.file.length() }
        return segments.filter { segment ->
            val expired = (segment.hour + 1) * HOUR_MS <= cutoff
            if (expired || size > logLimit) {
                val bytes = segment.file.length()
                deleteFiles(listOf(segment.file))
                size -= bytes
                false
            } else segment.file.exists()
        }
    }

    private companion object {
        const val HOUR_MS = 3_600_000L
        const val RETENTION_MS = 24 * HOUR_MS
        const val AGE_CHECK_MS = 60_000L
        val SEGMENT_NAME = Regex("([0-9]{1,12})-([0-9]{1,9})\\.log")
    }
}
