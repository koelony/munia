package dev.munia.android

internal data class LexiconEntry(val text: String, val code: String, val weight: Int)

internal class JyutpingEngine(entries: List<LexiconEntry>, private val lazySounds: Boolean = false) : InputEngine {
    private val dictionary = Node()
    private val abbreviations = Node()

    init {
        for (entry in entries.sortedWith(compareByDescending<LexiconEntry> { it.weight }.thenBy { it.text })) {
            val syllables = entry.code.split(' ')
            dictionary.add(syllables, entry)
            if (syllables.size > 1) abbreviations.add(syllables.map(::initial), entry)
        }
    }

    override fun handle(composition: Composition, key: EngineKey) = editCode(composition, key, ::lookup)

    private fun lookup(raw: String): Composition {
        val code = raw.lowercase()
        if (raw.any(Char::isUpperCase) || code.isEmpty() || code.length > MAX_CODE || code.any { it !in 'a'..'z' && it !in '1'..'6' }) {
            return Composition(raw)
        }
        val matches = mutableListOf<Ranked>()
        lookupWords(dictionary, code, 0, false, initialsOnly = false, matches)
        lookupWords(abbreviations, code, 0, false, initialsOnly = true, matches)
        if (matches.none { it.consumes == code.length && it.wordCode != null && it.text.codePointCount(0, it.text.length) > 1 }) {
            generatedWords(code, matches)
        }

        val candidates = matches.sortedWith(
            compareBy<Ranked> { it.tier }.thenByDescending { it.weight }
                .thenByDescending { it.consumes }.thenBy { it.text },
        ).asSequence().distinctBy { it.text to it.consumes }.take(MAX_CANDIDATES).map {
            Candidate("jyutping:${it.consumes}:${it.text}", it.text, it.consumes, "Jyutping",
                rankTier = it.tier.ordinal, learningId = it.wordCode?.let { code -> "$code:${it.text}" })
        }.toList()
        return Composition(raw, raw, candidates)
    }

    private fun lookupWords(
        root: Node,
        code: String,
        offset: Int,
        usedLazy: Boolean,
        initialsOnly: Boolean,
        output: MutableList<Ranked>,
    ) {
        for (edge in root.match(code, offset, allowLazy = lazySounds && !initialsOnly)) {
            val complete = edge.end == code.length
            val lazy = usedLazy || edge.lazy
            val tier = when {
                complete && lazy -> Tier.LAZY
                complete && initialsOnly -> Tier.INITIALS
                complete -> Tier.EXACT
                !initialsOnly && !lazy -> Tier.PREFIX
                else -> null
            }
            if (tier != null) {
                for (word in edge.node.words) output.add(Ranked(word.text, edge.end, word.weight.toLong(), tier, word.code))
            }
            if (!complete) lookupWords(edge.node, code, edge.end, lazy, initialsOnly, output)
        }
    }

    /** Keep a small set of complete parses at every offset, including distinct syllable splits. */
    private fun generatedWords(code: String, output: MutableList<Ranked>) {
        val parses = Array<List<Parse>>(code.length + 1) { emptyList() }
        parses[code.length] = listOf(Parse("", 0, 0))
        for (offset in code.lastIndex downTo 0) {
            val choices = mutableListOf<Parse>()
            for (edge in dictionary.match(code, offset, allowLazy = false)) {
                if (parses[edge.end].isEmpty()) continue
                for (word in edge.node.words.asSequence().filter { it.text.codePointCount(0, it.text.length) == 1 }.take(PARSE_WIDTH)) {
                    for (tail in parses[edge.end]) {
                        choices.add(Parse(word.text + tail.text, word.weight + tail.weight, 1 + tail.parts))
                    }
                }
            }
            parses[offset] = choices.sortedWith(
                compareBy<Parse> { it.parts }.thenByDescending { it.weight }.thenBy { it.text },
            ).distinctBy { it.text }.take(PARSE_WIDTH)
        }
        for (parse in parses[0].filter { it.parts > 1 }) {
            output.add(Ranked(parse.text, code.length, parse.weight / parse.parts, Tier.GENERATED))
        }
    }

    private enum class Tier { EXACT, INITIALS, PREFIX, LAZY, GENERATED }
    private data class Parse(val text: String, val weight: Long, val parts: Int)
    private data class Ranked(
        val text: String, val consumes: Int, val weight: Long, val tier: Tier, val wordCode: String? = null,
    )
    private data class Edge(val node: Node, val end: Int, val lazy: Boolean)

    private class Node {
        private val children = mutableMapOf<String, MutableMap<Char, Node>>()
        val words = mutableListOf<LexiconEntry>()

        fun add(syllables: List<String>, entry: LexiconEntry) {
            var node = this
            for (syllable in syllables) {
                node = node.children.getOrPut(syllable.dropLast(1)) { mutableMapOf() }
                    .getOrPut(syllable.last(), ::Node)
            }
            node.words.add(entry)
        }

        fun match(code: String, offset: Int, allowLazy: Boolean): List<Edge> = buildList {
            if (children.isEmpty()) return@buildList
            for (end in offset + 1..minOf(code.length, offset + MAX_SYLLABLE + 2)) {
                if (code[end - 1] in '1'..'6') break
                val spelling = code.substring(offset, end)
                val tone = code.getOrNull(end)?.takeIf { it in '1'..'6' }
                val endWithTone = if (tone == null) end else end + 1
                fun addSpelling(key: String, lazy: Boolean) {
                    val choices = children[key] ?: return
                    if (tone == null) choices.values.forEach { add(Edge(it, endWithTone, lazy)) }
                    else choices[tone]?.let { add(Edge(it, endWithTone, lazy)) }
                }
                addSpelling(spelling, lazy = false)
                if (allowLazy) lazyInitial(spelling)?.let { addSpelling(it, lazy = true) }
            }
        }
    }

    private companion object {
        const val MAX_CODE = 96
        const val MAX_SYLLABLE = 7
        const val MAX_CANDIDATES = 120
        const val PARSE_WIDTH = 12

        fun initial(syllable: String): String {
            val onset = syllable.take(2).takeIf { it in setOf("ng", "gw", "kw") } ?: syllable.take(1)
            return onset + syllable.last()
        }

        fun lazyInitial(spelling: String): String? = when {
            spelling.startsWith("ng") && spelling.getOrNull(2) in vowels -> spelling.drop(2)
            spelling.first() in vowels -> "ng$spelling"
            spelling.getOrNull(1) in vowels && spelling.first() == 'n' -> "l" + spelling.drop(1)
            spelling.getOrNull(1) in vowels && spelling.first() == 'l' -> "n" + spelling.drop(1)
            else -> null
        }

        val vowels = setOf('a', 'e', 'i', 'o', 'u', 'y')
    }
}
