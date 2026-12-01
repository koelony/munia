package dev.munia.android

internal enum class ChineseLayout(val title: String) {
    JYUTPING("粵拼"), CANGJIE("倉頡"), QUICK("速成"),
}

internal object CangjieKeys {
    const val RADICALS = "日月金木水火土竹戈十大中一弓人心手口尸廿山女田難卜重"

    fun radical(letter: Char): Char = RADICALS.getOrElse(letter.lowercaseChar() - 'a') { letter }

    fun display(code: String) = code.map(::radical).joinToString("")

    fun quick(code: String) = if (code.length <= 1) code else "${code.first()}${code.last()}"
}

internal class ShapeEngine(
    entries: List<LexiconEntry>,
    private val layout: ChineseLayout,
    private val wildcard: Boolean = false,
) : InputEngine {
    private val maximum = if (layout == ChineseLayout.QUICK) 2 else 5
    private val table = entries.sortedBy { it.code }

    override fun handle(composition: Composition, key: EngineKey): EngineResult {
        if (key is EngineKey.Insert &&
            (composition.raw.length + key.text.length > maximum ||
                key.text.any { it.lowercaseChar() !in 'a'..'z' && !(wildcard && it == '*') })
        ) return EngineResult(composition)
        return editCode(composition, key, ::lookup)
    }

    private fun lookup(raw: String): Composition {
        if (raw.isEmpty()) return Composition()
        val code = raw.lowercase()
        val prefix = code.substringBefore('*')
        val interval = table.subList(lowerBound(prefix), lowerBound(prefix + "{"))
        val matches = interval.asSequence().filter { entry ->
            entry.code.length >= code.length && code.indices.all { index ->
                code[index] == '*' || code[index] == entry.code[index]
            }
        }.sortedWith(compareBy<LexiconEntry> { it.code.length != code.length }
            .thenByDescending { it.weight }.thenBy { it.text }.thenBy { it.code })
            .distinctBy { it.text }.take(120).map { entry ->
                Candidate("${layout.name}:${entry.code}:${entry.text}", entry.text, raw.length, layout.title,
                    rankTier = if (entry.code.length == code.length) 0 else 1,
                    learningId = "${entry.code}:${entry.text}")
            }.toList()
        return Composition(raw, CangjieKeys.display(raw), matches)
    }

    private fun lowerBound(code: String): Int {
        val index = table.binarySearchBy(code) { it.code }
        if (index < 0) return -index - 1
        var first = index
        while (first > 0 && table[first - 1].code == code) first--
        return first
    }
}
