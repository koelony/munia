package dev.munia.android

import android.os.Handler
import android.os.Looper
import android.text.Selection
import android.view.View
import android.view.inputmethod.BaseInputConnection
import java.time.Duration
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Plan `hold-to-talk`: quick text only ever replaces characters it wrote itself. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QuickTextFieldTest {
    /** Another app's field, reached the way Android lets an accessibility service reach it. */
    private class Editor(start: String) : BaseInputConnection(View(RuntimeEnvironment.getApplication()), true), BubbleEditorConnection {
        var keepsText = true
        var answers = true
        var lag = 0
        var writes = 0
        private val content = checkNotNull(editable)
        val text get() = content.toString()

        init {
            content.append(start)
            select(start.length)
        }

        fun select(start: Int, end: Int = start) = Selection.setSelection(content, start, end)
        fun type(words: String) = super.commitText(words, 1)

        override fun getSurroundingText(before: Int, after: Int): BubbleSurroundingText? {
            if (!answers) return null
            if (lag > 0) { lag--; return BubbleSurroundingText("", 0, 0) }
            return getSurroundingText(before, after, 0)?.let { BubbleSurroundingText(it.text, it.selectionStart, it.selectionEnd) }
        }

        override fun commitText(text: String) {
            writes++
            // Android ends the keyboard's composing text before an accessibility service writes.
            finishComposingText()
            if (keepsText) super.commitText(text, 1)
        }

        override fun deleteBefore(count: Int) {
            deleteSurroundingText(count, 0)
        }
    }

    private var rejection: String? = null
    private var blocked: String? = null
    private var visible = true
    private lateinit var editor: Editor

    private fun field(start: String = "", cursor: Int = start.length): QuickTextField {
        editor = Editor(start)
        editor.select(cursor)
        return QuickTextField(Handler(Looper.getMainLooper()), Executor { it.run() }, { editor }, { rejection }, { 0 },
            { visible && it.trim() in editor.text }, { blocked = it })
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))

    private fun QuickTextField.write(words: String) { show(words); settle() }

    private fun QuickTextField.finish(words: String): QuickTextEnd {
        var end: QuickTextEnd? = null
        settle(words) { end = it }
        settle()
        return checkNotNull(end)
    }

    @Test fun textGrowsAndThePolishedTextReplacesIt() {
        val field = field("Hi.")
        field.write("um hello")
        assertEquals("Hi. um hello", editor.text)
        field.write("um hello there wold")
        field.write("um hello there world")
        assertEquals("Hi. um hello there world", editor.text)
        assertEquals(QuickTextEnd.WRITTEN, field.finish("Hello there, world."))
        assertEquals("Hi. Hello there, world.", editor.text)
    }

    @Test fun wordsGoBetweenTheUsersOwn() {
        val field = field("你好世界", cursor = 2)
        field.write("今日")
        field.write("今日天氣")
        field.finish("今日天氣幾好")
        assertEquals("你好今日天氣幾好世界", editor.text)
        val english = field("one four", cursor = 3)
        english.write("two")
        assertEquals("one two four", editor.text)
        english.finish("two three")
        assertEquals("one two three four", editor.text)
    }

    @Test fun anEmojiIsNeverCutInHalf() {
        assertEquals(1, QuickTextField.commonStart("a😀", "a😁"))
        val field = field()
        field.write("好😀")
        field.write("好😁")
        assertEquals("好😁", editor.text)
    }

    @Test fun cancellingTakesOnlyTheQuickTextOut() {
        val field = field("Keep me. And me", cursor = 8)
        field.write("not this")
        assertEquals("Keep me. not this And me", editor.text)
        field.remove()
        settle()
        assertEquals("Keep me. And me", editor.text)
        assertFalse(field.inUse)
    }

    @Test fun cancellingBeforeTheFirstWriteLandsWritesNothing() {
        val field = field("Hi")
        field.show("late")
        field.remove()
        settle()
        assertEquals("Hi", editor.text)
    }

    @Test fun typingDuringTheHoldStopsEveryFurtherChange() {
        val field = field()
        field.write("quick words")
        editor.type("!")
        field.write("quick words and more")
        assertEquals("quick words!", editor.text)
        assertEquals("text_or_selection_changed", blocked)
        assertEquals(QuickTextEnd.KEPT, field.finish("Quick words, and more."))
        field.remove()
        settle()
        assertEquals("quick words!", editor.text)
    }

    @Test fun aMovedCursorIsNotFollowed() {
        val field = field("Dear all, ")
        field.write("see you soon")
        editor.select(4)
        assertEquals(QuickTextEnd.KEPT, field.finish("See you soon."))
        assertEquals("Dear all, see you soon", editor.text)
    }

    @Test fun theSameWordsElsewhereAreNotMistakenForTheQuickText() {
        val field = field("好 and ")
        field.write("好")
        editor.select(1) // After the user's own 好.
        assertEquals(QuickTextEnd.KEPT, field.finish("好的"))
        assertEquals("好 and 好", editor.text)
    }

    @Test fun rawTextThatStaysCountsAsInsertedEvenIfTheCursorMoved() {
        val field = field()
        field.write("the whole take")
        editor.select(0)
        assertEquals(QuickTextEnd.WRITTEN, field.finish("the whole take"))
        assertEquals("the whole take", editor.text)
    }

    @Test fun aSelectionIsLeftToTheNormalDelivery() {
        val field = field("replace me")
        editor.select(0, 10)
        field.write("quick")
        assertEquals("replace me", editor.text)
        assertEquals(QuickTextEnd.UNTOUCHED, field.finish("Final"))
        assertEquals(0, editor.writes)
    }

    @Test fun composingTextOfTheKeyboardSurvives() {
        val field = field("Hey ")
        field.write("quick brown")
        // A keyboard may mark the word at the cursor as composing. Deleting would then skip it and take other text.
        editor.setComposingRegion(10, 15)
        field.write("quick red")
        assertEquals("Hey quick red", editor.text)
    }

    @Test fun anotherEditorOrAPasswordFieldGetsNothing() {
        for (reason in listOf("password", "focused_editor_changed", "own_keyboard")) {
            rejection = null
            val field = field("mine")
            field.write("quick")
            rejection = reason
            field.write("quick text")
            assertEquals(QuickTextEnd.KEPT, field.finish("Quick text."))
            assertEquals("mine quick", editor.text)
            assertEquals(reason, blocked)
        }
    }

    @Test fun aSilentEditorGetsNoQuickText() {
        val field = field("Hi")
        editor.answers = false
        field.write("quick")
        assertEquals("no_surrounding_text", blocked)
        assertEquals(QuickTextEnd.UNTOUCHED, field.finish("Final"))
        assertEquals("Hi", editor.text)
    }

    @Test fun aSlowEditorIsAskedAgain() {
        val field = field()
        field.write("one")
        editor.lag = 2
        field.write("one two")
        assertEquals("one two", editor.text)
        assertNull(blocked)
    }

    @Test fun anEditorThatDropsTextIsReported() {
        val field = field()
        editor.keepsText = false
        assertEquals(QuickTextEnd.KEPT, field.finish("Final"))
        assertEquals("", editor.text)
    }

    @Test fun onlyTheNewestWordsAreWrittenAndTheFinalOnesWin() {
        val field = field()
        var end: QuickTextEnd? = null
        field.show("a")
        field.show("a b")
        field.settle("A, b.") { end = it }
        field.show("a b c")
        settle()
        assertEquals(QuickTextEnd.WRITTEN, end)
        assertEquals("A, b.", editor.text)
        assertEquals("one write", 1, editor.writes)
    }

    @Test fun noSpeechInTheEndEmptiesTheField() {
        val field = field("Hi")
        field.write("invented")
        assertEquals(QuickTextEnd.WRITTEN, field.finish(""))
        assertEquals("Hi", editor.text)
    }

    @Test fun nothingHappensAfterTheServiceStops() {
        val field = field("Hi")
        field.show("late")
        field.close()
        settle()
        assertEquals("Hi", editor.text)
    }
}
