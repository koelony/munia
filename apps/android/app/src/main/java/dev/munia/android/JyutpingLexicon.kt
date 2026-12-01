package dev.munia.android

import android.content.res.AssetManager
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream

internal object JyutpingLexicon {
    private const val MAGIC = 0x4d4a4c31  // MJL1
    private const val MAX_ENTRIES = 2_000_000
    private val reading = Regex("[a-z]{1,7}[1-6]( [a-z]{1,7}[1-6])*")

    fun load(assets: AssetManager): List<JyutpingEntry> {
        val local = try {
            assets.open("jyutping.mjl").use(::readIndex)
        } catch (_: IOException) {
            null
        }
        return local ?: assets.open("jyutping-dev-seed.tsv").bufferedReader().use { seed ->
            seed.lineSequence().filter { it.isNotBlank() && !it.startsWith('#') }.map { line ->
                val (text, code, weight) = line.split('\t')
                JyutpingEntry(text, code, weight.toInt())
            }.toList()
        }
    }

    fun readIndex(stream: InputStream): List<JyutpingEntry> {
        val input = DataInputStream(stream.buffered())
        if (input.readInt() != MAGIC) throw IOException("Unsupported Jyutping index")
        val count = input.readInt()
        if (count !in 1..MAX_ENTRIES) throw IOException("Invalid Jyutping index count")
        return List(count) {
            val codeLength = input.readUnsignedShort()
            val textLength = input.readUnsignedShort()
            val weight = input.readInt()
            val code = input.readString(codeLength)
            val text = input.readString(textLength)
            if (weight < 0 || text.isBlank() || !reading.matches(code)) throw IOException("Invalid Jyutping entry")
            JyutpingEntry(text, code, weight)
        }.also {
            if (input.read() != -1) throw IOException("Unexpected bytes after Jyutping index")
        }
    }

    private fun DataInputStream.readString(length: Int): String =
        ByteArray(length).also { readFully(it) }.toString(Charsets.UTF_8)
}
