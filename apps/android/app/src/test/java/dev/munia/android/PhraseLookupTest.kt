package dev.munia.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhraseLookupTest {
    @Test fun groupsHanPrefixesDeduplicatesAndRanksBySeedWeight() {
        val index = AssociatedPhrases(listOf(
            LexiconEntry("唔好", "m4 hou2", 10), LexiconEntry("唔該", "m4 goi1", 20),
            LexiconEntry("唔好", "m4 hou3", 7), LexiconEntry("唔好呀", "m4 hou2 aa3", 6),
            LexiconEntry("唔OK", "m4 ou1 kei1", 40), LexiconEntry("好", "hou2", 9),
            LexiconEntry("𠵱家", "ji1 gaa1", 8),
        ))
        assertEquals(listOf("該", "好", "好呀"), index.after("唔").map { it.text })
        assertEquals(listOf("呀"), index.after("我唔好").map { it.text })
        assertEquals(listOf("家"), index.after("𠵱").map { it.text })
        assertTrue(index.after("xyz").isEmpty())
    }

    @Test fun codeLookupComposesIndependentTablesAndPreservesMultipleExactReadings() {
        val jyutping = listOf(LexiconEntry("明", "ming4", 20), LexiconEntry("明", "ming2", 10),
            LexiconEntry("明", "ming4", 5), LexiconEntry("明白", "ming4 baak6", 99))
        val cangjie = listOf(LexiconEntry("明", "ab", 20))
        val quick = listOf(LexiconEntry("明", "hb", 10))
        val result = CandidateCodes.lookup("明", jyutping, cangjie, quick)
        assertEquals(CandidateCodes(listOf("ming4", "ming2"), listOf("ab"), listOf("hb")), result)
        assertEquals("日月", CangjieKeys.display(result.cangjie.single()))
        assertEquals(CandidateCodes(listOf("ming4 baak6"), emptyList(), emptyList()),
            CandidateCodes.lookup("明白", jyutping, cangjie, quick))
    }
}
