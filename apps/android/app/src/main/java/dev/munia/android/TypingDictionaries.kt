package dev.munia.android

import android.content.res.AssetManager

internal data class TypingDictionary(val entries: List<LexiconEntry>, val imported: Boolean, val generation: Int? = null)

internal class TypingDictionaries(private val assets: AssetManager) {
    private val jyutping by lazy { JyutpingLexicon.load(assets) }
    val associatedEntries by lazy { if (jyutping.imported) JyutpingLexicon.seed(assets) else jyutping.entries }
    private val cangjieSeed by lazy { ShapeLexicon.seed(assets) }
    private val local = mutableMapOf<Pair<Int, Boolean>, TypingDictionary?>()
    private val selected = mutableMapOf<Pair<ChineseLayout, Int>, TypingDictionary>()

    private fun imported(generation: Int, quick: Boolean): TypingDictionary? {
        val key = generation to quick
        if (key !in local) local[key] = ShapeLexicon.loadLocal(assets, generation, quick)
        return local[key]
    }

    fun hasGeneration3() = imported(3, false) != null || imported(3, true) != null

    fun table(layout: ChineseLayout, generation: Int): TypingDictionary = selected.getOrPut(layout to generation) {
        when (layout) {
            ChineseLayout.JYUTPING -> jyutping
            ChineseLayout.CANGJIE -> imported(generation, false)
                ?: imported(5, false) ?: cangjieSeed
            ChineseLayout.QUICK -> imported(generation, true) ?: run {
                val source = table(ChineseLayout.CANGJIE, generation)
                if (source.generation != generation) imported(5, true)?.let { return@getOrPut it }
                source.copy(entries = ShapeLexicon.deriveQuick(source.entries))
            }
        }
    }
}
