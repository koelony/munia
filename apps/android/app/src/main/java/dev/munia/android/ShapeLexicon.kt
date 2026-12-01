package dev.munia.android

import android.content.res.AssetManager
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream

internal object ShapeLexicon {
    const val GENERATION = 5

    fun loadCangjie(assets: AssetManager): List<LexiconEntry> =
        loadLocal(assets, quick = false) ?: assets.open("cangjie5-dev-seed.tsv").bufferedReader().use { seed ->
            seed.lineSequence().filter { it.isNotBlank() && !it.startsWith('#') }.map { line ->
                val (text, code, weight) = line.split('\t')
                LexiconEntry(text, code, weight.toInt())
            }.toList()
        }

    fun loadQuick(assets: AssetManager, cangjie: List<LexiconEntry>): List<LexiconEntry> =
        loadLocal(assets, quick = true) ?: deriveQuick(cangjie)

    fun deriveQuick(cangjie: List<LexiconEntry>) =
        cangjie.map { it.copy(code = CangjieKeys.quick(it.code)) }
            .groupBy { it.code to it.text }.values.map { alternatives -> alternatives.maxBy { it.weight } }

    private fun loadLocal(assets: AssetManager, quick: Boolean): List<LexiconEntry>? = try {
        val scheme = if (quick) "quick" else "cangjie"
        assets.open("$scheme$GENERATION.mcl").use { readIndex(it, GENERATION, quick) }
    } catch (_: IOException) {
        null
    }

    fun readIndex(stream: InputStream, generation: Int, quick: Boolean): List<LexiconEntry> {
        val input = DataInputStream(stream.buffered())
        val scheme = if (quick) 1 else 0
        if (input.readInt() != 0x4d434c31 || input.readUnsignedByte() != generation ||
            input.readUnsignedByte() != scheme) throw IOException("Incompatible shape index")
        val max = if (quick) 2 else 5
        return input.readLexiconEntries { code -> code.length in 1..max && code.all { it in 'a'..'z' } }
    }
}
