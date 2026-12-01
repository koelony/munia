package dev.munia.android

internal data class LexiconEntry(val text: String, val code: String, val weight: Int)

internal class JyutpingEngine(
    private val index: JyutpingIndex,
    private val lazySounds: Boolean = false,
) : InputEngine {
    constructor(entries: List<LexiconEntry>, lazySounds: Boolean = false) : this(JyutpingIndex(entries), lazySounds)

    private val singleCharacters = mutableMapOf<Int, List<LexiconEntry>>()

    override fun handle(composition: Composition, key: EngineKey) = editCode(composition, key, ::lookup)

    private fun lookup(raw: String): Composition {
        val code = raw.lowercase()
        if (raw.any(Char::isUpperCase) || code.isEmpty() || code.length > MAX_CODE || code.any { it !in 'a'..'z' && it !in '1'..'6' }) {
            return Composition(raw)
        }
        val matches = mutableListOf<Ranked>()
        val syllables = spellings(index.syllables, code, allowLazy = lazySounds)
        val initials = spellings(index.initials, code, allowLazy = false)
        val hasPhrase = lookupWords(index.full, syllables, initialsOnly = false, matches)
        val hasAbbreviation = lookupWords(index.abbreviated, initials, initialsOnly = true, matches)
        if (!hasPhrase && !hasAbbreviation) generatedWords(syllables, matches)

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
        view: JyutpingIndex.View,
        spellings: List<List<Spelling>>,
        initialsOnly: Boolean,
        output: MutableList<Ranked>,
    ): Boolean {
        val length = spellings.size
        var hasPhrase = false
        fun scan(interval: JyutpingIndex.Interval, depth: Int, offset: Int, usedLazy: Boolean) {
            for (spelling in spellings[offset]) {
                val hit = view.follow(interval, depth, spelling.token) ?: continue
                val complete = spelling.end == length
                val lazy = usedLazy || spelling.lazy
                val tier = when {
                    complete && lazy -> Tier.LAZY
                    complete && initialsOnly -> Tier.INITIALS
                    complete -> Tier.EXACT
                    !initialsOnly && !lazy -> Tier.PREFIX
                    else -> null
                }
                if (tier != null) {
                    val words = view.words(hit, depth + 1)
                    if (complete && !hasPhrase) hasPhrase = words.any {
                        it.text.codePointCount(0, it.text.length) > 1
                    }
                    val seen = HashSet<String>()
                    for (word in words) {
                        if (!seen.add(word.text)) continue
                        output.add(Ranked(word.text, spelling.end, word.weight.toLong(), tier, word.code))
                        if (seen.size == MAX_CANDIDATES) break
                    }
                }
                if (!complete) scan(hit, depth + 1, spelling.end, lazy)
            }
        }
        scan(view.start, 0, 0, false)
        return hasPhrase
    }

    private fun spellings(tokens: JyutpingIndex.Tokens, code: String, allowLazy: Boolean): List<List<Spelling>> =
        List(code.length) { offset ->
            buildList {
                for (end in offset + 1..minOf(code.length, offset + MAX_SYLLABLE + 2)) {
                    if (code[end - 1] in '1'..'6') break
                    val spelling = code.substring(offset, end)
                    val tone = code.getOrNull(end)?.takeIf { it in '1'..'6' }
                    val endWithTone = if (tone == null) end else end + 1
                    fun addSpelling(key: String, lazy: Boolean) {
                        tokens.forEachTone(key, tone) { token -> add(Spelling(token, endWithTone, lazy)) }
                    }
                    addSpelling(spelling, lazy = false)
                    if (allowLazy) lazyInitial(spelling)?.let { addSpelling(it, lazy = true) }
                }
            }
        }

    /** Keep a small set of complete parses at every offset, including distinct syllable splits. */
    private fun generatedWords(spellings: List<List<Spelling>>, output: MutableList<Ranked>) {
        val length = spellings.size
        val parses = Array<List<Parse>>(length + 1) { emptyList() }
        parses[length] = listOf(Parse("", 0, 0))
        val dictionary = index.full
        for (offset in spellings.indices.reversed()) {
            val choices = mutableListOf<Parse>()
            for (spelling in spellings[offset]) {
                val tails = parses[spelling.end]
                if (spelling.lazy || tails.isEmpty()) continue
                val characters = singleCharacters.getOrPut(spelling.token) {
                    val hit = dictionary.follow(dictionary.start, 0, spelling.token)
                    if (hit == null) emptyList()
                    else dictionary.words(hit, 1).asSequence()
                        .filter { it.text.codePointCount(0, it.text.length) == 1 }.take(PARSE_WIDTH).toList()
                }
                for (word in characters) {
                    for (tail in tails) choices.add(Parse(word.text + tail.text, word.weight + tail.weight, 1 + tail.parts))
                }
            }
            parses[offset] = choices.sortedWith(
                compareBy<Parse> { it.parts }.thenByDescending { it.weight }.thenBy { it.text },
            ).distinctBy { it.text }.take(PARSE_WIDTH)
        }
        for (parse in parses[0].filter { it.parts > 1 }) {
            output.add(Ranked(parse.text, length, parse.weight / parse.parts, Tier.GENERATED))
        }
    }

    private enum class Tier { EXACT, INITIALS, PREFIX, LAZY, GENERATED }
    private data class Parse(val text: String, val weight: Long, val parts: Int)
    private data class Ranked(
        val text: String, val consumes: Int, val weight: Long, val tier: Tier, val wordCode: String? = null,
    )
    private data class Spelling(val token: Int, val end: Int, val lazy: Boolean)

    private companion object {
        const val MAX_CODE = 96
        const val MAX_SYLLABLE = 7
        const val MAX_CANDIDATES = 120
        const val PARSE_WIDTH = 12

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
