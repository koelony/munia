package dev.munia.android

internal class AssociatedPhrases(entries: List<LexiconEntry>) {
    // A prefix is a contiguous range in lexicographic order. Retain the rows, not
    // copies of every prefix and suffix. Short suggestions are constructed on demand.
    private val table = entries.filter { entry ->
        val text = entry.text
        if (text.codePointCount(0, text.length) < 2) false
        else text.codePoints().allMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN }
    }.sortedWith(compareBy<LexiconEntry> { it.text }.thenByDescending { it.weight })
    private val longestPrefix = table.maxOfOrNull { it.text.offsetByCodePoints(it.text.length, -1) } ?: 0

    /** Prefer the longest known context, then try shorter Han suffixes. */
    fun after(text: String): List<Candidate> {
        val start = (text.length - longestPrefix).coerceAtLeast(0)
        for (index in start until text.length) {
            val prefix = text.substring(index)
            val rows = table.subList(lowerBound(prefix), table.size).asSequence()
                .takeWhile { it.text.startsWith(prefix) }
                .filter { it.text.length > prefix.length }
                .distinctBy { it.text }
                .sortedWith(compareByDescending<LexiconEntry> { it.weight }.thenBy { it.text })
                .map { Candidate(it.text, it.text.substring(prefix.length), 0, "聯想詞", learningId = it.text) }
                .toList()
            if (rows.isNotEmpty()) return rows
        }
        return emptyList()
    }

    private fun lowerBound(prefix: String): Int {
        var from = 0
        var to = table.size
        while (from < to) {
            val middle = (from + to) ushr 1
            if (table[middle].text < prefix) from = middle + 1 else to = middle
        }
        return from
    }

    fun context(previous: String, committed: String): String = (previous + committed).takeLast(longestPrefix)
}
