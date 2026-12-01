package dev.munia.android

internal data class CandidateCodes(
    val jyutping: List<String>,
    val cangjie: List<String>,
    val quick: List<String>,
) {
    companion object {
        fun lookup(
            text: String,
            jyutping: List<LexiconEntry>,
            cangjie5: List<LexiconEntry>,
            quick: List<LexiconEntry>,
        ) = CandidateCodes(jyutping.codesFor(text), cangjie5.codesFor(text), quick.codesFor(text))

        private fun List<LexiconEntry>.codesFor(text: String) = asSequence().filter { it.text == text }
            .sortedWith(compareByDescending<LexiconEntry> { it.weight }.thenBy { it.code })
            .map { it.code }.distinct().toList()
    }
}
