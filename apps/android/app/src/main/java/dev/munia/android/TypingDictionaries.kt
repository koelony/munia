package dev.munia.android

import android.content.res.AssetManager
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

internal data class TypingDictionary(val entries: List<LexiconEntry>, val imported: Boolean, val generation: Int? = null)
internal data class DictionarySummary(val count: Int, val imported: Boolean, val generation: Int?)
internal data class DictionaryStatus(val hasGeneration3: Boolean, val tables: Map<ChineseLayout, DictionarySummary>)

internal class TypingDictionaries(private val assets: AssetManager, seedAssets: AssetManager = assets) {
    private val names by lazy { assets.list("").orEmpty().toSet() }
    private val jyutpingSeed by lazy { TypingDictionary(JyutpingLexicon.seed(seedAssets), imported = false) }
    private val cangjieSeed by lazy { ShapeLexicon.seed(seedAssets) }
    private val quickSeed by lazy { cangjieSeed.copy(entries = ShapeLexicon.deriveQuick(cangjieSeed.entries)) }
    private val jyutping by lazy { JyutpingLexicon.loadLocal(assets) ?: jyutpingSeed }
    val associatedEntries get() = jyutpingSeed.entries

    // Imported caches are confined to one worker. The IME can read seeds without waiting on it.
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Munia typing dictionaries") }
    private val main = Handler(Looper.getMainLooper())
    private val local = mutableMapOf<Pair<Int, Boolean>, TypingDictionary?>()
    private val selected = mutableMapOf<Pair<ChineseLayout, Int>, TypingDictionary>()
    private val statuses = mutableMapOf<Int, DictionaryStatus>()

    fun <T> background(read: () -> T, ready: (T) -> Unit) {
        worker.execute {
            val result = read()
            main.post { ready(result) }
        }
    }

    fun seed(layout: ChineseLayout): TypingDictionary = when (layout) {
        ChineseLayout.JYUTPING -> jyutpingSeed
        ChineseLayout.CANGJIE -> cangjieSeed
        ChineseLayout.QUICK -> quickSeed
    }

    fun hasImports() = names.any { it == "jyutping.mjl" || it in shapeNames }

    fun hasImport(layout: ChineseLayout, generation: Int): Boolean = when (layout) {
        ChineseLayout.JYUTPING -> "jyutping.mjl" in names
        ChineseLayout.CANGJIE -> "cangjie$generation.mcl" in names || "cangjie5.mcl" in names
        ChineseLayout.QUICK -> hasImport(ChineseLayout.CANGJIE, generation) ||
            "quick$generation.mcl" in names || "quick5.mcl" in names
    }

    private fun imported(generation: Int, quick: Boolean): TypingDictionary? {
        val key = generation to quick
        if (key !in local) local[key] = ShapeLexicon.loadLocal(assets, generation, quick)
        return local[key]
    }

    // Called on the dictionary worker for any table that can contain imported data.
    fun table(layout: ChineseLayout, generation: Int): TypingDictionary = selected.getOrPut(layout to generation) {
        when (layout) {
            ChineseLayout.JYUTPING -> jyutping
            ChineseLayout.CANGJIE -> imported(generation, false)
                ?: imported(5, false) ?: cangjieSeed
            ChineseLayout.QUICK -> imported(generation, true) ?: run {
                val source = table(ChineseLayout.CANGJIE, generation)
                if (source.generation != generation) imported(5, true)?.let { return@getOrPut it }
                if (!source.imported) quickSeed else source.copy(entries = ShapeLexicon.deriveQuick(source.entries))
            }
        }
    }

    fun seedStatus() = DictionaryStatus(false, ChineseLayout.entries.associateWith { seed(it).summary() })

    fun status(generation: Int): DictionaryStatus = statuses.getOrPut(generation) {
        DictionaryStatus(
            imported(3, false) != null || imported(3, true) != null,
            ChineseLayout.entries.associateWith { table(it, generation).summary() },
        )
    }

    fun codes(text: String, generation: Int, seedOnly: Boolean): Pair<CandidateCodes, Int> {
        fun load(layout: ChineseLayout, version: Int) = if (seedOnly) seed(layout) else table(layout, version)
        val quick = load(ChineseLayout.QUICK, generation)
        return CandidateCodes.lookup(
            text, load(ChineseLayout.JYUTPING, 5).entries, load(ChineseLayout.CANGJIE, 5).entries, quick.entries,
        ) to (quick.generation ?: 5)
    }

    private fun TypingDictionary.summary() = DictionarySummary(entries.size, imported, generation)

    private companion object {
        val shapeNames = setOf("cangjie3.mcl", "cangjie5.mcl", "quick3.mcl", "quick5.mcl")
    }
}
