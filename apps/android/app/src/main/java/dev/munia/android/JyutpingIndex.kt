package dev.munia.android

/**
 * Two sorted views over one flat syllable buffer. A prefix is an interval in a view,
 * so the index needs no object or hash map for each prefix in an imported table.
 */
internal class JyutpingIndex(val entries: List<LexiconEntry>) {
    private val offsets = IntArray(entries.size + 1)
    private val tokens = IntArray(entries.sumOf { entry -> 1 + entry.code.count { it == ' ' } })
    val syllables = Tokens()
    val initials = Tokens()
    private val initialTokens: IntArray
    val full: View
    val abbreviated: View

    init {
        var position = 0
        for ((row, entry) in entries.withIndex()) {
            var start = 0
            do {
                val end = entry.code.indexOf(' ', start).let { if (it < 0) entry.code.length else it }
                tokens[position++] = syllables.add(entry.code.substring(start, end))
                start = end + 1
            } while (start < entry.code.length)
            offsets[row + 1] = position
        }
        initialTokens = IntArray(syllables.size + 1)
        for ((code, id) in syllables.ids) {
            val digraph = code.length >= 3 && (code.startsWith("ng") || code.startsWith("gw") || code.startsWith("kw"))
            val onset = if (digraph) code.take(2) else code.take(1)
            initialTokens[id] = initials.add(onset + code.last())
        }
        full = View(Array(entries.size) { it }, false)
        val phraseRows = entries.indices.filter { offsets[it + 1] - offsets[it] > 1 }
        abbreviated = View(phraseRows.toTypedArray(), true)
    }

    inner class View(rows: Array<Int>, private val abbreviated: Boolean) {
        private val sorted: IntArray

        init {
            rows.sortWith { a, b -> compare(a, b) }
            sorted = rows.toIntArray()
        }

        val start get() = Interval(0, sorted.size)

        fun follow(interval: Interval, depth: Int, token: Int): Interval? {
            val start = lowerBound(interval, depth, token)
            val end = lowerBound(Interval(start, interval.end), depth, token + 1)
            return if (start < end) Interval(start, end) else null
        }

        fun words(interval: Interval, depth: Int): List<LexiconEntry> {
            val end = lowerBound(interval, depth, 1)
            if (end == interval.start) return emptyList()
            return object : AbstractList<LexiconEntry>() {
                override val size get() = end - interval.start
                override fun get(index: Int): LexiconEntry {
                    if (index !in indices) throw IndexOutOfBoundsException(index)
                    return entries[sorted[interval.start + index]]
                }
            }
        }

        private fun lowerBound(interval: Interval, depth: Int, token: Int): Int {
            var from = interval.start
            var to = interval.end
            while (from < to) {
                val middle = (from + to) ushr 1
                if (token(sorted[middle], depth) < token) from = middle + 1 else to = middle
            }
            return from
        }

        private fun compare(a: Int, b: Int): Int {
            var depth = 0
            while (true) {
                val x = token(a, depth)
                val y = token(b, depth)
                if (x != y) return x - y
                if (x == 0) break
                depth++
            }
            val left = entries[a]
            val right = entries[b]
            return right.weight.compareTo(left.weight).takeIf { it != 0 }
                ?: left.text.compareTo(right.text)
        }

        private fun token(row: Int, depth: Int): Int {
            val at = offsets[row] + depth
            if (at >= offsets[row + 1]) return 0
            val raw = tokens[at]
            return if (abbreviated) initialTokens[raw] else raw
        }
    }

    data class Interval(val start: Int, val end: Int)

    class Tokens {
        private val spelling = HashMap<String, IntArray>()
        val ids: Map<String, Int> get() = known
        private val known = HashMap<String, Int>()
        val size get() = known.size

        fun add(code: String): Int = known.getOrPut(code) {
            val next = known.size + 1
            val tones = spelling.getOrPut(code.dropLast(1)) { IntArray(6) }
            tones[code.last() - '1'] = next
            next
        }

        fun forEachTone(key: String, tone: Char?, visit: (Int) -> Unit) {
            val tones = spelling[key] ?: return
            if (tone != null) {
                val selected = tones[tone - '1']
                if (selected != 0) visit(selected)
            } else {
                for (id in tones) if (id != 0) visit(id)
            }
        }
    }
}
