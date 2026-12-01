package dev.munia.android

import android.text.InputType
import android.view.inputmethod.EditorInfo
import org.junit.Assert.*
import org.junit.Test

class CandidateLearningTest {
    private var disk = emptyMap<String, LearnedCount>()
    private var today = 100L
    private var reads = 0
    private var writes = 0
    private val learning = CandidateLearning({ reads++; disk }, { disk = it; writes++ }, { today })
    private val scope = { "table-v1" }
    private val first = candidate("甲")
    private val second = candidate("乙")
    private val choices = listOf(first, second)

    @Test fun explicitCountsReorderOnlyWithinAMatchTierAndTable() {
        val prefix = candidate("前", tier = 1)
        learning.record(second, scope, true)
        learning.record(prefix, scope, true)
        assertEquals(listOf(second, first, prefix), learning.rank(choices + prefix, scope, true))
        assertEquals(choices, learning.rank(choices, { "table-v2" }, true))
        assertEquals(choices, learning.rank(choices, scope, false))
    }

    @Test fun countsDecayInWeeksAndExpire() {
        repeat(4) { learning.record(second, scope, true) }
        assertEquals(4, disk.values.single().score(today))
        today += 7
        assertEquals(2, disk.values.single().score(today))
        today += 14
        assertEquals(choices, learning.rank(choices, scope, true))
        learning.record(first, scope, true)
        assertEquals(1, disk.size)
    }

    @Test fun boundsCountsAndRecordsAndResetClearsMemoryAndStorage() {
        repeat(CandidateLearning.MAX_COUNT + 10) { learning.record(second, scope, true) }
        assertEquals(CandidateLearning.MAX_COUNT, disk.values.single().count)
        repeat(CandidateLearning.MAX_ENTRIES + 5) { learning.record(candidate("entry-$it"), scope, true) }
        assertEquals(CandidateLearning.MAX_ENTRIES, disk.size)
        assertEquals(second, learning.rank(choices, scope, true).first())
        val encoded = CandidateLearning.write(disk)
        assertFalse(encoded.contains("entry-"))
        assertEquals(disk, CandidateLearning.read(encoded))
        learning.reset()
        assertTrue(disk.isEmpty())
        assertEquals(choices, learning.rank(choices, scope, true))
    }

    @Test fun protectedFieldsAndOptOutNeverReadOrWriteLearnedState() {
        val text = InputType.TYPE_CLASS_TEXT
        val editor = KeyboardEditor.from(text, 0)
        val noLearning = KeyboardEditor.from(text, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        val incognito = KeyboardEditor.from(text, 0, privateImeOptions = "other, dev.munia.android.incognito")
        val password = KeyboardEditor.from(text or InputType.TYPE_TEXT_VARIATION_PASSWORD, 0)
        val number = KeyboardEditor.from(InputType.TYPE_CLASS_NUMBER, 0)
        for (allowed in listOf(
            editor.allowsLearning(false, false),
            editor.allowsLearning(true, true),
            noLearning.allowsLearning(true, false),
            incognito.allowsLearning(true, false),
            password.allowsLearning(true, false),
            number.allowsLearning(true, false),
        )) {
            assertFalse(allowed)
            assertSame(choices, learning.rank(choices, scope, allowed))
            learning.record(second, scope, allowed)
        }
        assertTrue(editor.allowsLearning(true, false))
        assertEquals(0, reads)
        assertEquals(0, writes)
    }

    @Test fun generatedChoicesAndLiteralTextCannotBecomeLearnedEntries() {
        val generated = second.copy(learningId = null)
        learning.record(generated, scope, true)
        assertEquals(0, writes)
        assertEquals(0, reads)
    }

    @Test fun changesToTableAndSchemeProduceDifferentStorageScopes() {
        val row = LexiconEntry("甲", "a", 5)
        val scope = learningScope("cangjie5", listOf(row))
        assertEquals(scope, learningScope("cangjie5", listOf(row)))
        assertNotEquals(scope, learningScope("quick5", listOf(row)))
        assertNotEquals(scope, learningScope("cangjie5", listOf(row.copy(weight = 6))))
    }

    private fun candidate(text: String, tier: Int = 0) =
        Candidate(text, text, 1, "test", rankTier = tier, learningId = "code:$text")
}
