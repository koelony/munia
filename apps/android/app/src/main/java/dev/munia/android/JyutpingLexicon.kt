package dev.munia.android

import android.content.res.AssetManager
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream

internal object JyutpingLexicon {
    private const val MAGIC = 0x4d4a4c31  // MJL1
    private val reading = Regex("[a-z]{1,7}[1-6]( [a-z]{1,7}[1-6])*")

    fun load(assets: AssetManager): TypingDictionary {
        val local = try {
            assets.open("jyutping.mjl").use(::readIndex)
        } catch (_: IOException) {
            null
        }
        return if (local != null) TypingDictionary(local, imported = true)
        else TypingDictionary(seed(assets), imported = false)
    }

    fun seed(assets: AssetManager): List<LexiconEntry> =
        assets.open("jyutping-dev-seed.tsv").bufferedReader().use { seed ->
            seed.lineSequence().filter { it.isNotBlank() && !it.startsWith('#') }.map { line ->
                val (text, code, weight) = line.split('\t')
                LexiconEntry(text, code, weight.toInt())
            }.toList()
        }

    fun readIndex(stream: InputStream): List<LexiconEntry> {
        val input = DataInputStream(stream.buffered())
        if (input.readInt() != MAGIC) throw IOException("Unsupported Jyutping index")
        return input.readLexiconEntries(reading::matches)
    }
}

internal fun DataInputStream.readLexiconEntries(validCode: (String) -> Boolean): List<LexiconEntry> {
    val count = readInt()
    if (count !in 1..2_000_000) throw IOException("Invalid lexicon index count")
    return List(count) {
        val codeLength = readUnsignedShort()
        val textLength = readUnsignedShort()
        val weight = readInt()
        val code = readString(codeLength)
        val text = readString(textLength)
        if (weight < 0 || text.isBlank() || !validCode(code)) throw IOException("Invalid lexicon entry")
        LexiconEntry(text, code, weight)
    }.also {
        if (read() != -1) throw IOException("Unexpected bytes after lexicon index")
    }
}

private fun DataInputStream.readString(length: Int): String =
    ByteArray(length).also { readFully(it) }.toString(Charsets.UTF_8)
