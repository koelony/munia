package dev.munia.android

import android.content.res.AssetManager
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream

internal object ShapeLexicon {
    fun seed(assets: AssetManager): TypingDictionary =
        assets.open("cangjie5-dev-seed.tsv").bufferedReader().use { seed ->
            val entries = seed.lineSequence().filter { it.isNotBlank() && !it.startsWith('#') }.map { line ->
                val (text, code, weight) = line.split('\t')
                LexiconEntry(text, code, weight.toInt())
            }.toList()
            TypingDictionary(entries, imported = false, generation = 5)
        }

    fun deriveQuick(cangjie: List<LexiconEntry>): List<LexiconEntry> {
        val quick = LinkedHashMap<Pair<String, String>, LexiconEntry>()
        for (entry in cangjie) {
            val code = CangjieKeys.quick(entry.code)
            val key = code to entry.text
            if ((quick[key]?.weight ?: -1) < entry.weight) quick[key] = entry.copy(code = code)
        }
        return quick.values.toList()
    }

    fun loadLocal(assets: AssetManager, generation: Int, quick: Boolean): TypingDictionary? = try {
        val scheme = if (quick) "quick" else "cangjie"
        val entries = assets.open("$scheme$generation.mcl").use { readIndex(it, generation, quick) }
        TypingDictionary(entries, imported = true, generation = generation)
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
