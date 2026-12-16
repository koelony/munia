package dev.munia.android

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DictionaryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun unicodeAndPerPresetIdentity() {
        val term = DictionaryEntry(EntryType.WORD, " e\u0301 ", " sound ")
        val book = DictionaryBook().put(term)
        assertEquals("é", book.items.single().text)
        assertEquals("sound", book.items.single().extra)
        assertThrows(IllegalArgumentException::class.java) { book.put(DictionaryEntry(EntryType.WORD, "É")) }
        for (bad in listOf(" ", "a\u202eb", "\t", "a\nb", "x".repeat(101))) {
            assertThrows(IllegalArgumentException::class.java) { book.put(term.copy(text = bad)) }
        }
        assertEquals(100, dictionaryText("😀".repeat(100), 100).codePointCount(0, 200))
        assertThrows(IllegalArgumentException::class.java) {
            book.put(DictionaryEntry(EntryType.CORRECTION, "before", ""))
        }
        assertThrows(IllegalArgumentException::class.java) { book.put(term.copy(id = "invalid")) }
        val preset = DictionaryEntry(EntryType.PRESET, "Work")
        val both = book.put(preset).put(term.copy(id = newEntryId(), parent = preset.id))
        assertEquals(book, both.remove(preset.id))
    }

    @Test fun privateVersionedFileRoundTripsAndDoesNotReplaceNewerVersions() {
        val file = DictionaryFile(temp.root)
        val initial = file.read()
        val book = initial.book.put(DictionaryEntry(EntryType.WORD, "Android", "android"))
            .put(DictionaryEntry(EntryType.CORRECTION, "one", "two", enabled = false))
            .put(DictionaryEntry(EntryType.READY, "future-set"))
        file.write(DictionaryState(book))
        assertEquals(book, file.read().book)
        val path = File(temp.root, "dictionary.json")
        path.writeText("""{"version":1,"items":[]}""")
        assertEquals(DictionaryState(), file.read())
        val versionTwo = DictionaryState(book, "opaque")
        file.write(versionTwo)
        assertEquals(versionTwo, file.read())
        for (data in listOf("{", """{"version":999}""")) {
            path.writeText(data)
            assertThrows(Exception::class.java) { file.read() }
            assertEquals(data, path.readText())
        }
    }

    @Test fun bundlesOfflineAndCopiesNeverEditTheOriginal() {
        val ready = readReadyDictionaries(RuntimeEnvironment.getApplication())
        assertEquals(listOf("hk-places", "hk-mtr", "tech-terms"), ready.map { it.slug })
        assertNull(DictionaryBook().prompt(ready))
        val source = ready.first()
        val copy = DictionaryBook().duplicate(source, "Places")
        assertEquals(source.entries.size, copy.contents(copy.presets.single().id).size)
        assertNotEquals(source.entries.first().id, copy.items[1].id)
        val enabled = DictionaryBook().put(DictionaryEntry(EntryType.READY, source.slug))
        assertEquals(enabled.prompt(ready), copy.prompt(ready))
        assertNull(enabled.put(enabled.items.single().copy(enabled = false)).prompt(ready))
    }

    @Test fun requestBudgetsAndPersonalFirst() {
        val group = DictionaryEntry(EntryType.PRESET, "Work")
        val book = DictionaryBook(listOf(group) + List(201) {
            DictionaryEntry(EntryType.WORD, "word$it", parent = group.id)
        } + List(101) { DictionaryEntry(EntryType.CORRECTION, "a$it", "b") } +
            DictionaryEntry(EntryType.WORD, "Personal"))
        val json = JSONObject(book.prompt(emptyList())!!)
        assertEquals(200, json.getJSONArray("words").length())
        assertEquals("Personal", json.getJSONArray("words").getString(0))
        assertEquals(100, json.getJSONArray("corrections").length())
        val full = DictionaryBook(List(200) { DictionaryEntry(EntryType.WORD, "字\\\"".repeat(30) + it) })
        val payload = full.prompt(emptyList())!!
        assertTrue(payload.toByteArray().size in 7800..8192)
        assertTrue(JSONObject(payload).getJSONArray("words").length() < 200)
    }

    @Test fun oldPeersGetTheOriginalRequestsAndCapabilityMustBeBoolean() {
        val target = TranslationLanguage.entries.first()
        val prompt = DictionaryBook().put(DictionaryEntry(EntryType.CORRECTION, "a", "b")).prompt(emptyList())
        for (reply in listOf("", "{}", """{"dictionary":"true"}""", """{"dictionary":false}""")) {
            assertEquals(false, capabilitiesHealth(reply).dictionary)
        }
        assertEquals(true, capabilitiesHealth("""{"dictionary":true,"future":1}""").dictionary)
        assertFalse(JSONObject(polishPayload("text")!!.payload.decodeToString()).has("dictionary"))
        assertFalse(JSONObject(translationPayload("text", target).decodeToString()).has("dictionary"))
        for (bytes in listOf(polishPayload("text", prompt)!!.payload, translationPayload("text", target, prompt))) {
            val rule = JSONObject(bytes.decodeToString()).getJSONObject("dictionary")
                .getJSONArray("corrections").getJSONObject(0)
            assertEquals("a", rule.getString("from"))
            assertEquals("b", rule.getString("to"))
        }
    }
}
