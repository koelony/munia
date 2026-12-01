package dev.munia.android

import java.security.MessageDigest

internal data class LearnedCount(val count: Int, val day: Long) {
    fun score(today: Long): Int {
        val weeks = ((today - day).coerceAtLeast(0) / 7).coerceAtMost(6)
        return count shr weeks.toInt()
    }
}

/** Selection counts are keyed by opaque scoped IDs. All callers run on the IME thread. */
internal class CandidateLearning(
    private val load: () -> Map<String, LearnedCount>,
    private val save: (Map<String, LearnedCount>) -> Unit,
    private val day: () -> Long,
) {
    private var cache: Map<String, LearnedCount>? = null

    fun rank(candidates: List<Candidate>, scope: () -> String, allowed: Boolean): List<Candidate> {
        if (!allowed || candidates.size < 2 || candidates.none { it.learningId != null }) return candidates
        val records = current()
        if (records.isEmpty()) return candidates
        val today = day()
        val table = scope()
        return candidates.map { candidate ->
            val score = candidate.learningId?.let { records[key(table, it)]?.score(today) } ?: 0
            candidate to score
        }.sortedWith(compareBy<Pair<Candidate, Int>> { it.first.rankTier }.thenByDescending { it.second })
            .map { it.first }
    }

    fun record(candidate: Candidate, scope: () -> String, allowed: Boolean) {
        if (!allowed) return
        val id = candidate.learningId ?: return
        val key = key(scope(), id)
        val today = day()
        val entries = current().filterValues { it.score(today) > 0 }.toMutableMap()
        val old = entries[key]
        entries[key] = LearnedCount(((old?.score(today) ?: 0) + 1).coerceAtMost(MAX_COUNT),
            maxOf(today, old?.day ?: today))
        if (entries.size > MAX_ENTRIES) {
            val victim = entries.entries.asSequence().filter { it.key != key }
                .minWithOrNull(compareBy<Map.Entry<String, LearnedCount>> { it.value.score(today) }
                    .thenBy { it.value.day }.thenBy { it.key })
            if (victim != null) entries.remove(victim.key)
        }
        update(entries)
    }

    fun reset() = update(emptyMap())

    fun invalidate() { cache = null }

    private fun current() = cache ?: load().also { cache = it }

    private fun update(entries: Map<String, LearnedCount>) {
        cache = entries
        save(entries)
    }

    private fun key(scope: String, entry: String) = digest {
        update("$scope\u0000$entry".toByteArray())
    }

    companion object {
        const val MAX_COUNT = 32
        const val MAX_ENTRIES = 256

        fun read(encoded: String): Map<String, LearnedCount> = encoded.lineSequence().mapNotNull { line ->
            val item = line.split(':', limit = 3)
            if (item.size != 3 || item[0].length != 64 || item[0].any { it !in HEX }) return@mapNotNull null
            val count = item[1].toIntOrNull()?.takeIf { it in 1..MAX_COUNT } ?: return@mapNotNull null
            val day = item[2].toLongOrNull()?.takeIf { it in 0..10_000_000L } ?: return@mapNotNull null
            item[0] to LearnedCount(count, day)
        }.take(MAX_ENTRIES).toMap()

        fun write(entries: Map<String, LearnedCount>) =
            entries.entries.joinToString("\n") { (key, item) -> "$key:${item.count}:${item.day}" }
    }
}

internal fun learningScope(scheme: String, entries: List<LexiconEntry>): String = digest {
    update(scheme.toByteArray())
    for (entry in entries) update("\u0000${entry.code}\u0000${entry.text}\u0000${entry.weight}\n".toByteArray())
}

private const val HEX = "0123456789abcdef"

private fun digest(content: MessageDigest.() -> Unit): String {
    val digest = MessageDigest.getInstance("SHA-256").apply(content).digest()
    return buildString(64) {
        for (byte in digest) {
            val value = byte.toInt() and 255
            append(HEX[value shr 4])
            append(HEX[value and 15])
        }
    }
}
