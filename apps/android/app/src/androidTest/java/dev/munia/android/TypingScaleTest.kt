package dev.munia.android

import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import java.io.FileNotFoundException
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class TypingScaleTest {
    @Test fun syntheticScale() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val queries = try {
            assets.open("queries.tsv").bufferedReader().useLines { lines ->
                lines.map { row ->
                    val (mode, size, keys) = row.split('\t')
                    Query(mode, size.toInt(), keys)
                }.toList()
            }
        } catch (_: FileNotFoundException) {
            null
        }
        assumeTrue("Pass -PtypingBenchmarkAssets to enable the synthetic benchmark", queries != null)
        val inputs = checkNotNull(queries)
        val before = managedHeap()
        val jyutpingEntries = timed("Jyutping read") { assets.open("jyutping.mjl").use(JyutpingLexicon::readIndex) }
        assertEquals(200_000, jyutpingEntries.size)
        val jyutping = timed("Jyutping engine") { JyutpingEngine(jyutpingEntries) }
        val afterJyutping = managedHeap()
        val shapeEntries = timed("Cangjie read") {
            assets.open("cangjie5.mcl").use { ShapeLexicon.readIndex(it, 5, false) }
        }
        assertEquals(30_000, shapeEntries.size)
        val cangjie = timed("Cangjie engine") { ShapeEngine(shapeEntries, ChineseLayout.CANGJIE) }
        val quick = timed("Quick derive and build") {
            ShapeEngine(ShapeLexicon.deriveQuick(shapeEntries), ChineseLayout.QUICK)
        }
        val afterShape = managedHeap()
        val phrases = timed("Associated phrase index") { AssociatedPhrases(jyutpingEntries) }
        val afterPhrases = managedHeap()
        log("Managed heap delta (MiB): Jyutping ${mib(afterJyutping - before)}, " +
            "shape and Quick ${mib(afterShape - afterJyutping)}, phrases ${mib(afterPhrases - afterShape)}, " +
            "all ${mib(afterPhrases - before)}")

        // Warm the engine without including warm-up samples in the latency distribution.
        for (query in inputs) runKeys(query, jyutping, cangjie, quick)
        for ((group, samples) in inputs.groupBy { it.mode to it.size }) {
            val times = samples.flatMap { runKeys(it, jyutping, cangjie, quick) }.sorted()
            log("${group.first},${group.second},${times.size},${ms(percentile(times, 50))},${ms(percentile(times, 95))}")
        }
        // Keep tables and every measured structure live until after the heap readings.
        java.lang.ref.Reference.reachabilityFence(
            listOf(jyutpingEntries, jyutping, shapeEntries, cangjie, quick, phrases),
        )
    }

    @Test fun importedEngineBecomesReadyBehindSeed() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val assets = instrumentation.context.assets
        assumeTrue("Pass -PtypingBenchmarkAssets to enable synthetic imports",
            assets.list("").orEmpty().contains("jyutping.mjl"))
        val dictionaries = TypingDictionaries(assets, instrumentation.targetContext.assets)
        val engines = TypingEngines(dictionaries)
        val request = TypingEngineRequest(ChineseLayout.JYUTPING)
        var current: PreparedTypingEngine? = null
        val start = SystemClock.elapsedRealtimeNanos()
        instrumentation.runOnMainSync { current = engines.current(request) }
        val fallback = checkNotNull(current)
        log("Seed engine immediate: ${ms(SystemClock.elapsedRealtimeNanos() - start)} ms")
        assertFalse(fallback.imported)
        val mine = "ngodei".fold(Composition()) { composition, key ->
            fallback.engine.handle(composition, EngineKey.Insert(key.toString())).composition
        }
        assertTrue(mine.candidates.any { it.text == "我哋" })

        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            instrumentation.runOnMainSync { current = engines.current(request) }
            if (checkNotNull(current).imported) {
                log("Imported engine ready from first request: ${ms(SystemClock.elapsedRealtimeNanos() - start)} ms")
                return
            }
            SystemClock.sleep(20)
        }
        error("Imported engine did not become ready")
    }

    private fun runKeys(query: Query, jyutping: InputEngine, shape: InputEngine, quick: InputEngine): List<Long> {
        val engine = when (query.mode) {
            "shape" -> shape
            "quick" -> quick
            else -> jyutping
        }
        var composition = Composition()
        return query.keys.map { key ->
            val start = SystemClock.elapsedRealtimeNanos()
            composition = engine.handle(composition, EngineKey.Insert(key.toString())).composition
            SystemClock.elapsedRealtimeNanos() - start
        }
    }

    private fun managedHeap(): Long {
        val runtime = Runtime.getRuntime()
        repeat(3) {
            runtime.gc()
            SystemClock.sleep(40)
        }
        return runtime.totalMemory() - runtime.freeMemory()
    }

    private fun <T> timed(label: String, block: () -> T): T {
        val start = SystemClock.elapsedRealtimeNanos()
        return block().also { log("$label: ${ms(SystemClock.elapsedRealtimeNanos() - start)} ms") }
    }

    private fun ms(nanos: Long) = String.format(Locale.ROOT, "%.3f", nanos / 1_000_000.0)
    private fun mib(bytes: Long) = String.format(Locale.ROOT, "%.1f", bytes / 1048576.0)
    private fun percentile(sorted: List<Long>, p: Int) = sorted[(sorted.size * p + 99) / 100 - 1]
    private fun log(line: String) { Log.i("TypingScale", line) }

    private data class Query(val mode: String, val size: Int, val keys: String)
}
