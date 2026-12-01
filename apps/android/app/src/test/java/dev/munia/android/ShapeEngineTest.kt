package dev.munia.android

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class ShapeEngineTest {
    private val table = listOf(
        LexiconEntry("日", "a", 80), LexiconEntry("明", "ab", 100),
        LexiconEntry("甲", "abcde", 225), LexiconEntry("好", "vnd", 100),
    )
    private val cangjie = ShapeEngine(table, ChineseLayout.CANGJIE)

    @Test fun usesRadicalLabelsAndRetainsLatinLiteral() {
        val result = compose(cangjie, "AB")
        assertEquals("日月", result.display)
        assertEquals("明", result.candidates.first().text)
        assertEquals("AB", cangjie.handle(result, EngineKey.Literal()).commit?.text)
        assertEquals("日月金木水火土竹戈十大中一弓人心手口尸廿山女田難卜重", CangjieKeys.display("abcdefghijklmnopqrstuvwxyz"))
    }

    @Test fun exactCodesRankAboveHighWeightPrefixes() {
        assertEquals(listOf("日", "甲", "明"), compose(cangjie, "a").candidates.map { it.text })
        assertEquals(listOf("明", "甲"), compose(cangjie, "ab").candidates.map { it.text })
        assertEquals("abcde", compose(cangjie, "abcdef").raw)
    }

    @Test fun quickDerivesFirstLastAndDeduplicatesIdenticalResults() {
        val derived = ShapeLexicon.deriveQuick(table + LexiconEntry("好", "vd", 130))
        assertEquals(listOf(
            LexiconEntry("日", "a", 80), LexiconEntry("明", "ab", 100),
            LexiconEntry("甲", "ae", 225), LexiconEntry("好", "vd", 130),
        ), derived)
        val quick = ShapeEngine(derived, ChineseLayout.QUICK)
        assertEquals("女木", compose(quick, "vd").display)
        assertEquals("好", compose(quick, "vd").candidates.single().text)
        assertEquals("vd", compose(quick, "vdn").raw)
    }

    @Test fun wildcardIsOptInAndMatchesOneRadical() {
        assertEquals("", compose(cangjie, "*").raw)
        val wildcard = ShapeEngine(table, ChineseLayout.CANGJIE, wildcard = true)
        assertEquals("日*", compose(wildcard, "a*").display)
        assertEquals(listOf("明", "甲"), compose(wildcard, "a*").candidates.map { it.text })
        assertTrue(compose(wildcard, "*z").candidates.isEmpty())
    }

    @Test fun generationAndSchemeAreCheckedOnTheImportedIndex() {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeBytes("MCL1")
            out.writeByte(5)
            out.writeByte(1)
            out.writeInt(1)
            out.writeShort(2)
            val text = "樣甲".toByteArray()
            out.writeShort(text.size)
            out.writeInt(90)
            out.writeBytes("ab")
            out.write(text)
        }
        fun stream() = ByteArrayInputStream(bytes.toByteArray())
        assertEquals(listOf(LexiconEntry("樣甲", "ab", 90)), ShapeLexicon.readIndex(stream(), 5, quick = true))
        assertThrows(IOException::class.java) { ShapeLexicon.readIndex(stream(), 3, quick = true) }
        assertThrows(IOException::class.java) { ShapeLexicon.readIndex(stream(), 5, quick = false) }
    }

    @Test fun chineseLayoutSurvivesEnglishVoiceAndForcedEditors() {
        val editor = KeyboardEditor.from(android.text.InputType.TYPE_CLASS_TEXT, 0)
        val preferred = KeyboardState.restore("CHINESE", "QUICK").start(editor)
        assertEquals(ChineseLayout.QUICK, preferred.chineseLayout)
        val switched = preferred.selectChinese(ChineseLayout.CANGJIE)
        assertEquals(KeyboardMode.CHINESE, switched.mode)
        assertEquals(ChineseLayout.CANGJIE, switched.select(KeyboardMode.ENGLISH).chineseLayout)
        assertEquals(switched, switched.select(KeyboardMode.VOICE).returnToTyping())
        val number = switched.start(KeyboardEditor.from(android.text.InputType.TYPE_CLASS_NUMBER, 0))
        assertSame(number, number.selectChinese(ChineseLayout.QUICK))
        assertEquals(ChineseLayout.CANGJIE, number.start(editor).chineseLayout)
    }

    private fun compose(engine: InputEngine, raw: String) = raw.fold(Composition()) { composition, char ->
        engine.handle(composition, EngineKey.Insert(char.toString())).composition
    }
}
