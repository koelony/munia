package dev.munia.android

import android.content.res.AssetManager
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer

internal object JyutpingLexicon {
    private const val MAGIC = 0x4d4a4c31  // MJL1
    fun loadLocal(assets: AssetManager): TypingDictionary? = try {
        TypingDictionary(assets.open("jyutping.mjl").use(::readIndex), imported = true)
    } catch (_: IOException) {
        null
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
        return input.readLexiconEntries(::validReading)
    }

    private fun validReading(code: String): Boolean {
        var letters = 0
        var needsSpace = false
        for (char in code) {
            when {
                needsSpace && char == ' ' -> needsSpace = false
                needsSpace -> return false
                char in 'a'..'z' -> if (++letters > 7) return false
                char in '1'..'6' && letters > 0 -> {
                    letters = 0
                    needsSpace = true
                }
                else -> return false
            }
        }
        return needsSpace
    }
}

internal fun DataInputStream.readLexiconEntries(validCode: (String) -> Boolean): List<LexiconEntry> {
    val count = readInt()
    if (count !in 1..2_000_000) throw IOException("Invalid lexicon index count")
    val decoder = Charsets.UTF_8.newDecoder()
    var bytes = ByteBuffer.allocate(128)
    var characters = CharBuffer.allocate(128)
    fun readString(length: Int): String {
        if (length > bytes.capacity()) {
            bytes = ByteBuffer.allocate(length)
            characters = CharBuffer.allocate(length)
        }
        readFully(bytes.array(), 0, length)
        bytes.clear()
        bytes.limit(length)
        characters.clear()
        decoder.reset()
        decoder.decode(bytes, characters, true).let { if (it.isError) it.throwException() }
        decoder.flush(characters).let { if (it.isError) it.throwException() }
        return characters.flip().toString()
    }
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
