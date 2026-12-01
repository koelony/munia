package dev.munia.android

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class JyutpingEngineTest {
    private val entries = listOf(
        entry("我", "ngo5"), entry("哋", "dei6"), entry("地", "dei6", 120),
        entry("我哋", "ngo5 dei6", 80), entry("餓", "ngo6"),
    )

    @Test fun tonelessInputUsesWeightAndOffersASelectablePrefix() {
        val composition = compose(JyutpingEngine(entries), "ngodei")
        assertEquals("ngodei", composition.display)
        assertEquals("我哋", composition.candidates.first().text)
        val prefix = composition.candidates.first { it.text == "我" }
        assertEquals(3, prefix.consumes)
        val result = JyutpingEngine(entries).handle(composition, EngineKey.Select(prefix.id))
        assertEquals("我", result.commit?.text)
        assertEquals("dei", result.composition.raw)
    }

    @Test fun explicitTonesConstrainEachSyllable() {
        val engine = JyutpingEngine(entries)
        assertEquals(listOf("我哋"), full(engine, "ngo5dei6"))
        assertFalse(full(engine, "ngo6dei6").contains("我哋"))
        assertTrue(full(engine, "ngo5dei1").isEmpty())
        assertEquals(listOf("餓"), full(engine, "ngo6"))
    }

    @Test fun bothValidSyllableSplitsCanProduceCandidates() {
        val engine = JyutpingEngine(listOf(
            entry("星", "sing1"), entry("柯", "o1"),
            entry("先", "sin1"), entry("歌", "go1"),
        ))
        assertEquals(setOf("星柯", "先歌"), full(engine, "singo").toSet())
        assertEquals(listOf("星柯"), full(engine, "sing1o1"))
        assertEquals(listOf("先歌"), full(engine, "sin1go1"))
    }

    @Test fun initialsKeepDigraphsAndRankBelowCompleteCandidates() {
        val engine = JyutpingEngine(entries + listOf(
            entry("五", "ng5", 1), entry("你個", "nei5 go3", 900),
        ))
        assertEquals(listOf("我哋"), full(engine, "ngd"))
        assertEquals("我哋", compose(engine, "ngd").candidates.first().text)
        assertEquals(listOf("五", "你個"), full(engine, "ng"))
        assertTrue(full(engine, "ng6d").isEmpty())
    }

    @Test fun lazyInitialsAreOptInToneAwareAndFollowExactMatches() {
        val data = listOf(
            entry("你", "nei5", 1), entry("李", "lei5", 400),
            entry("愛", "ngoi3", 300), entry("哀", "oi1", 2),
        )
        assertEquals(listOf("你"), full(JyutpingEngine(data), "nei5"))
        val engine = JyutpingEngine(data, lazySounds = true)
        assertEquals(listOf("你", "李"), full(engine, "nei5"))
        assertEquals(listOf("哀", "愛"), full(engine, "oi"))
        assertEquals(listOf("愛"), full(engine, "oi3"))
        assertTrue(full(engine, "lei6").isEmpty())
    }

    @Test fun exactPhrasesSuppressCompositesAndCompositesFollowLexiconEntries() {
        val phrase = JyutpingEngine(entries)
        assertEquals(listOf("我哋"), full(phrase, "ngodei"))
        assertFalse(compose(phrase, "ngodei").candidates.any { it.text == "我地" || it.text == "餓哋" })

        val characters = entries.filter { it.text != "我哋" }
        val withoutPhrase = JyutpingEngine(characters)
        val candidates = compose(withoutPhrase, "ngodei").candidates
        assertEquals("我", candidates.first().text)
        assertTrue(candidates.any { it.text == "我哋" && it.learningId == null })
        val firstComposite = candidates.indexOfFirst { it.learningId == null }
        assertTrue(firstComposite > 0)
        assertTrue(candidates.drop(firstComposite).all { it.learningId == null })

        val singleCodePhrase = JyutpingEngine(characters + entry("樣甲", "ngodei1"))
        assertFalse(compose(singleCodePhrase, "ngodei").candidates.any { it.learningId == null })
    }

    @Test fun denseToneBucketsStillProduceTheGlobalTopCandidatesWithoutDuplicates() {
        val crowded = (0 until 480).map { i ->
            val score = 1000 + i
            entry((0x4e00 + i % 240).toChar().toString(), "ngo" + (1 + i / 240), score)
        }
        val engine = JyutpingEngine(crowded)
        val highest = (0x4e00 + 239).toChar().toString()
        assertEquals(highest, full(engine, "ngo").first())
        assertEquals(highest, full(engine, "ngo1").first())
        assertEquals(120, full(engine, "ngo").distinct().size)
    }

    @Test fun englishLiteralPreservesOriginalCaseAndUnknownSpelling() {
        val engine = JyutpingEngine(entries)
        val unknown = compose(engine, "Figma")
        assertEquals("Figma", unknown.display)
        assertEquals("Figma ", engine.handle(unknown, EngineKey.Literal(" ")).commit?.text)
        val capitalized = compose(engine, "NgoDei")
        assertTrue(capitalized.candidates.isEmpty())
        assertEquals("NgoDei。", engine.handle(capitalized, EngineKey.Boundary("。")).commit?.text)
    }

    @Test fun loadsVersionedIndexFromSyntheticBytes() {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            val code = "zaap3 nei5".toByteArray()
            val text = "樣乙".toByteArray()
            out.writeBytes("MJL1")
            out.writeInt(1)
            out.writeShort(code.size)
            out.writeShort(text.size)
            out.writeInt(70)
            out.write(code)
            out.write(text)
        }
        val entries = JyutpingLexicon.readIndex(ByteArrayInputStream(bytes.toByteArray()))
        assertEquals(listOf(entry("樣乙", "zaap3 nei5", 70)), entries)
        assertEquals(listOf("樣乙"), full(JyutpingEngine(entries), "zaapnei"))
    }

    @Test fun invalidIndexVersionsAreRejected() {
        assertThrows(IOException::class.java) {
            JyutpingLexicon.readIndex(ByteArrayInputStream("MJL2".toByteArray()))
        }
    }

    @Test fun malformedUtf8RejectsAnOtherwiseValidEntry() {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeBytes("MJL1")
            out.writeInt(1)
            out.writeShort(2)
            out.writeShort(2)
            out.writeInt(100)
            out.writeBytes("a1")
            out.write(byteArrayOf(0xc3.toByte(), 0x28.toByte()))
        }
        assertThrows(IOException::class.java) {
            JyutpingLexicon.readIndex(ByteArrayInputStream(bytes.toByteArray()))
        }
    }

    private fun full(engine: JyutpingEngine, code: String) =
        compose(engine, code).candidates.filter { it.consumes == code.length }.map { it.text }

    private fun compose(engine: JyutpingEngine, code: String) =
        code.fold(Composition()) { composition, char ->
            engine.handle(composition, EngineKey.Insert(char.toString())).composition
        }

    private fun entry(text: String, code: String, weight: Int = 100) = LexiconEntry(text, code, weight)
}
