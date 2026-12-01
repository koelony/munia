package dev.munia.android

import android.text.InputType
import org.junit.Assert.*
import org.junit.Test

class EmojiPaletteTest {
    @Test fun allSixCategoriesOfferDistinctSystemEmoji() {
        val emojis = EmojiCategory.entries.flatMap { it.emojis }
        assertEquals(6, EmojiCategory.entries.size)
        assertEquals(150, emojis.size)
        assertEquals(emojis.size, emojis.distinct().size)
        assertTrue(emojis.none { emoji -> emoji.codePoints().anyMatch { it in 0x1f3fb..0x1f3ff } })
    }

    @Test fun recentsAreMostRecentFirstBoundedAndValidatePersistedEntries() {
        val faces = EmojiCategory.FACES.emojis
        val history = faces.fold(emptyList<String>(), EmojiRecents::add)
        assertEquals(faces.takeLast(EmojiRecents.LIMIT).reversed(), history)
        assertEquals(listOf("😀", "😃"), EmojiRecents.read("😀\nnot an emoji\n😃\n😀"))
        assertEquals(listOf("😃", "😀"), EmojiRecents.add(listOf("😀", "😃"), "😃"))
        assertEquals(history, EmojiRecents.add(history, "not an emoji"))
    }

    @Test fun emojiPageRemembersItsOriginAndHonorsEditorRestrictions() {
        val state = KeyboardState.restore(null).start(KeyboardEditor.from(InputType.TYPE_CLASS_TEXT, 0))
        val symbols = state.showPage(KeyboardPage.NUMBERS)
        val emoji = symbols.showPage(KeyboardPage.EMOJI)
        assertEquals(KeyboardPage.EMOJI, emoji.page)
        assertEquals(KeyboardPage.NUMBERS, emoji.pageBeforeEmoji)
        assertEquals(KeyboardPage.NUMBERS, emoji.showPage(emoji.pageBeforeEmoji).page)
        for (kind in listOf(InputType.TYPE_CLASS_NUMBER, InputType.TYPE_CLASS_PHONE,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)) {
            val restricted = state.start(KeyboardEditor.from(kind, 0))
            assertSame(restricted, restricted.showPage(KeyboardPage.EMOJI))
        }
    }
}
