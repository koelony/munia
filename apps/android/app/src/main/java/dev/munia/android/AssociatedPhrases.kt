package dev.munia.android

internal class AssociatedPhrases(entries: List<LexiconEntry>) {
    private val byPrefix: Map<String, List<Candidate>> = buildMap {
        val grouped = mutableMapOf<String, MutableMap<String, LexiconEntry>>()
        for (entry in entries) {
            val text = entry.text
            val points = text.codePoints().toArray()
            if (points.size < 2 || !points.all(::isHan)) continue
            for (length in 1 until points.size) {
                val split = text.offsetByCodePoints(0, length)
                val prefix = text.substring(0, split)
                val suffix = text.substring(split)
                val endings = grouped.getOrPut(prefix) { mutableMapOf() }
                if ((endings[suffix]?.weight ?: -1) < entry.weight) endings[suffix] = entry
            }
        }
        for ((prefix, endings) in grouped) {
            put(prefix, endings.entries.sortedWith(
                compareByDescending<Map.Entry<String, LexiconEntry>> { it.value.weight }.thenBy { it.key },
            ).map { (suffix, entry) ->
                Candidate(entry.text, suffix, 0, "聯想詞", learningId = entry.text)
            })
        }
    }

    private val longestPrefix = byPrefix.keys.maxOfOrNull(String::length) ?: 0

    /** Prefer the longest known context, then try shorter Han suffixes. */
    fun after(text: String): List<Candidate> {
        val start = (text.length - longestPrefix).coerceAtLeast(0)
        for (index in start until text.length) {
            byPrefix[text.substring(index)]?.let { return it }
        }
        return emptyList()
    }

    fun context(previous: String, committed: String): String = (previous + committed).takeLast(longestPrefix)
}

private fun isHan(point: Int) = Character.UnicodeScript.of(point) == Character.UnicodeScript.HAN
