package dev.munia.android

internal data class TypingEngineRequest(
    val layout: ChineseLayout,
    val generation: Int = 5,
    val lazySounds: Boolean = false,
    val wildcard: Boolean = false,
)

internal class PreparedTypingEngine(
    val engine: InputEngine,
    layout: ChineseLayout,
    table: TypingDictionary,
) {
    val imported = table.imported
    val scope by lazy { learningScope(layout.name.lowercase() + (table.generation ?: ""), table.entries) }
}

/** Main-thread callers always get an engine immediately. Only the worker builds imported indexes. */
internal class TypingEngines(private val dictionaries: TypingDictionaries) {
    private val seeds = mutableMapOf<TypingEngineRequest, PreparedTypingEngine>()
    private val ready = mutableMapOf<TypingEngineRequest, PreparedTypingEngine>()
    private val pending = mutableSetOf<TypingEngineRequest>()
    private val seedJyutping by lazy { JyutpingIndex(dictionaries.seed(ChineseLayout.JYUTPING).entries) }
    private val importedJyutping by lazy { JyutpingIndex(dictionaries.table(ChineseLayout.JYUTPING, 5).entries) }

    fun current(request: TypingEngineRequest): PreparedTypingEngine {
        ready[request]?.let { return it }
        val fallback = seeds.getOrPut(request.copy(generation = 5)) {
            build(request, dictionaries.seed(request.layout), seed = true)
        }
        if (dictionaries.hasImport(request.layout, request.generation) && pending.add(request)) {
            dictionaries.background(read = {
                val table = dictionaries.table(request.layout, request.generation)
                if (!table.imported) fallback
                else build(request, table, seed = false).also { it.scope }
            }) {
                ready[request] = it
                pending.remove(request)
            }
        }
        return fallback
    }

    private fun build(request: TypingEngineRequest, table: TypingDictionary, seed: Boolean): PreparedTypingEngine {
        val engine = when (request.layout) {
            ChineseLayout.JYUTPING -> JyutpingEngine(if (seed) seedJyutping else importedJyutping, request.lazySounds)
            else -> ShapeEngine(table.entries, request.layout, request.wildcard)
        }
        return PreparedTypingEngine(engine, request.layout, table)
    }
}
