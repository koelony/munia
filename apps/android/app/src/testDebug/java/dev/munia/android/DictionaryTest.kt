package dev.munia.android

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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
        val split = DictionaryState(book).withCloud("first", CloudDictionary(book, """{"owner":"first"}"""))
            .withCloud("second", CloudDictionary())
        file.write(split)
        assertEquals(split, file.read())
        for (data in listOf("{", """{"version":999}""")) {
            path.writeText(data)
            assertThrows(Exception::class.java) { file.read() }
            assertEquals(data, path.readText())
        }
    }

    private fun legacy(book: DictionaryBook, synced: List<DictionaryEntry>?): String? {
        val versions = JSONObject()
        synced?.forEachIndexed { index, entry ->
            versions.put(entry.id, JSONArray().put(index + 1).put(entry.digest()))
        }
        val checkpoint = synced?.let {
            JSONObject().put("owner", "first").put("epoch", "previous").put("cursor", it.size)
                .put("versions", versions).toString()
        }
        val data = JSONObject().put("version", 2).put("items", JSONArray(book.items.map { it.encode() }))
            .put("checkpoint", checkpoint)
        File(temp.root, "dictionary.json").writeText(data.toString())
        return checkpoint
    }

    @Test fun migrationKeepsAnEnabledBookAndPendingAddsEditsAndDeletesTogether() {
        val synced = DictionaryEntry(EntryType.WORD, "Finch")
        val deleted = DictionaryEntry(EntryType.WORD, "Robin")
        val pending = DictionaryBook().put(synced.copy(extra = "fin-ch"))
            .put(DictionaryEntry(EntryType.CORRECTION, "air", "Air"))
        val checkpoint = legacy(pending, listOf(synced, deleted))
        val file = DictionaryFile(temp.root)
        val migrated = file.read("first")
        assertEquals(DictionaryBook(), migrated.book)
        assertEquals(CloudDictionary(pending, checkpoint), migrated.clouds["first"])
        assertEquals(DictionaryBook(), migrated.cloud("second").book)
        assertEquals(migrated, file.read(null))
        val local = DictionaryBook().put(DictionaryEntry(EntryType.WORD, "Device"))
        file.write(migrated.copy(book = local))
        assertEquals(migrated.copy(book = local), file.read("second"))
    }

    @Test fun unsyncedV2StaysLocalAndAnInactiveCheckpointCannotUploadLaterDeviceEdits() {
        val file = DictionaryFile(temp.root)
        val preset = DictionaryEntry(EntryType.PRESET, "Account preset")
        val synced = DictionaryEntry(EntryType.WORD, "Account word", parent = preset.id)
        val device = DictionaryEntry(EntryType.WORD, "Device word", parent = preset.id)
        val book = DictionaryBook().put(preset).put(synced).put(device)
        legacy(book, null)
        assertEquals(DictionaryState(book), file.read("first"))
        legacy(book, listOf(preset, synced, DictionaryEntry(EntryType.WORD, "Missing")))
        val migrated = file.read("second")
        assertEquals(listOf(device), migrated.book.contents(preset.id))
        assertNotEquals(preset.text, migrated.book.presets.single().text)
        assertEquals(listOf(preset, synced), migrated.cloud("first").book.items)
        val checkpoint = JSONObject(migrated.cloud("first").checkpoint!!)
        assertEquals(0, checkpoint.getInt("cursor"))
        assertEquals(2, checkpoint.getJSONObject("versions").length())
        assertFalse(checkpoint.getJSONObject("versions").has(device.id))
        assertEquals(migrated, file.read("first"))
    }

    @Test fun renamingAnOldPresetWhileOfflineDoesNotDiscardItsCachedChildrenOrUploadTheName() {
        val preset = DictionaryEntry(EntryType.PRESET, "Private", enabled = false)
        val cached = DictionaryEntry(EntryType.WORD, "Finch", parent = preset.id)
        val renamed = preset.copy(text = "Device")
        legacy(DictionaryBook().put(renamed).put(cached), listOf(preset, cached))
        val state = DictionaryFile(temp.root).read()
        assertEquals(listOf(renamed), state.book.items)
        val cloud = state.cloud("first")
        assertEquals(listOf(cached), cloud.book.contents(preset.id))
        val placeholder = cloud.book.presets.single()
        assertNotEquals(renamed.text, placeholder.text)
        assertFalse(placeholder.enabled)
        val versions = JSONObject(cloud.checkpoint!!).getJSONObject("versions")
        assertEquals(placeholder.digest(), versions.getJSONArray(preset.id).getString(1))
    }

    @Test fun localPrecedenceCoversWordsAndRulesAndIgnoresLegacyReadyMadeRecords() {
        val preset = DictionaryEntry(EntryType.PRESET, "Local")
        val local = DictionaryBook().put(preset)
            .put(DictionaryEntry(EntryType.WORD, "Finch", parent = preset.id))
            .put(DictionaryEntry(EntryType.CORRECTION, "tea", "Local tea", preset.id))
            .put(DictionaryEntry(EntryType.CORRECTION, "pear", "Skipped", enabled = false))
            .put(DictionaryEntry(EntryType.READY, "hk-places", enabled = true))
        val cloud = DictionaryBook().put(preset.copy(enabled = false))
            .put(DictionaryEntry(EntryType.WORD, "Invisible", parent = preset.id))
            .put(DictionaryEntry(EntryType.WORD, "ＦINCH"))
            .put(DictionaryEntry(EntryType.WORD, "Fern"))
            .put(DictionaryEntry(EntryType.CORRECTION, "Ｔea", "Other tea"))
            .put(DictionaryEntry(EntryType.CORRECTION, "pear", "Pair"))
            .put(DictionaryEntry(EntryType.READY, "tech-terms", enabled = true))
        val prompt = JSONObject(local.prompt(cloud)!!)
        assertEquals("""["Finch","Fern"]""", prompt.getJSONArray("words").toString())
        val rules = prompt.getJSONArray("corrections")
        assertEquals(2, rules.length())
        assertEquals("Local tea", rules.getJSONObject(0).getString("to"))
        assertEquals("Pair", rules.getJSONObject(1).getString("to"))
        val full = DictionaryBook(List(200) { DictionaryEntry(EntryType.WORD, "Local$it") })
        val overflow = DictionaryBook().put(DictionaryEntry(EntryType.WORD, "Cloud"))
        assertEquals(full.prompt(), full.prompt(overflow))
    }

    @Test fun speechGetsActiveWordsWithPronunciationsWithinTheRecognizerLimits() {
        val off = DictionaryEntry(EntryType.PRESET, "Off", enabled = false)
        val local = DictionaryBook().put(off)
            .put(DictionaryEntry(EntryType.WORD, "Hidden", parent = off.id))
            .put(DictionaryEntry(EntryType.WORD, "Claude", "claw-ed"))
            .put(DictionaryEntry(EntryType.WORD, "Tauri", "tauri"))
            .put(DictionaryEntry(EntryType.WORD, "w".repeat(41)))
            .put(DictionaryEntry(EntryType.CORRECTION, "tea", "tee"))
        val cloud = DictionaryBook().put(DictionaryEntry(EntryType.WORD, "CLAUDE", "other"))
            .put(DictionaryEntry(EntryType.WORD, "鰂魚涌"))
        assertEquals(
            """{"words":[{"word":"Claude","pronunciation":"claw-ed"},{"word":"Tauri"},{"word":"鰂魚涌"}]}""",
            local.speechWords(cloud))
        assertNull(DictionaryBook().put(DictionaryEntry(EntryType.CORRECTION, "a", "b")).speechWords())
        val many = DictionaryBook(List(100) { DictionaryEntry(EntryType.WORD, "w$it", "p".repeat(37)) })
        val words = JSONObject(many.speechWords()!!).getJSONArray("words")
        assertEquals(40, words.length())
        assertEquals(10, (0 until 40).count { words.getJSONObject(it).has("pronunciation") })
    }

    @Test fun textRequestsCarryPronunciationsOnlyAfterTheWordsFit() {
        val book = DictionaryBook().put(DictionaryEntry(EntryType.WORD, "Claude", "claw-ed"))
            .put(DictionaryEntry(EntryType.WORD, "Tauri"))
        val prompt = book.prompt()!!
        assertEquals("""[{"word":"Claude","pronunciation":"claw-ed"}]""",
            JSONObject(prompt).getJSONArray("pronunciations").toString())
        assertEquals("""{"words":["Claude","Tauri"],"corrections":[]}""", withoutPronunciations(prompt))
        val many = DictionaryBook(List(200) { DictionaryEntry(EntryType.WORD, "w$it", "詞".repeat(20)) }).prompt()!!
        assertTrue(many.toByteArray().size in 8000..8192)
        assertEquals(200, JSONObject(many).getJSONArray("words").length())
        assertTrue(JSONObject(many).getJSONArray("pronunciations").length() in 1..199)
    }

    @Test fun copyingASelectedWordOrCorrectionCreatesIndependentPersonalEntries() {
        val group = DictionaryEntry(EntryType.PRESET, "Work")
        val word = DictionaryEntry(EntryType.WORD, "Jasmine", "jas-min", group.id)
        val rule = DictionaryEntry(EntryType.CORRECTION, "right", "write", group.id, enabled = false)
        val cloud = DictionaryBook().copyToPersonal(word).copyToPersonal(rule)
        val copies = cloud.contents("")
        assertEquals(word.copy(parent = "", id = copies[0].id), copies[0])
        assertEquals(rule.copy(parent = "", id = copies[1].id), copies[1])
        assertNotEquals(word.id, copies[0].id)
        assertNotEquals(rule.id, copies[1].id)
        assertThrows(IllegalArgumentException::class.java) { cloud.copyToPersonal(rule) }
        assertThrows(IllegalArgumentException::class.java) { cloud.copyToPersonal(word) }
    }

    @Test fun legacyReadyMadeRecordsRoundTripWithoutInjectingIntoPrompts() {
        val enabled = DictionaryBook()
            .put(DictionaryEntry(EntryType.READY, "hk-places", enabled = true))
            .put(DictionaryEntry(EntryType.READY, "hk-mtr", enabled = true))
            .put(DictionaryEntry(EntryType.READY, "tech-terms", enabled = false))
        assertNull(enabled.prompt())
        assertNull(DictionaryBook().prompt(enabled))
        val file = DictionaryFile(temp.root)
        file.write(DictionaryState(enabled))
        assertEquals(enabled, file.read().book)
    }

    @Test fun requestBudgetsAndPersonalFirst() {
        val group = DictionaryEntry(EntryType.PRESET, "Work")
        val book = DictionaryBook(listOf(group) + List(201) {
            DictionaryEntry(EntryType.WORD, "word$it", parent = group.id)
        } + List(101) { DictionaryEntry(EntryType.CORRECTION, "a$it", "b") } +
            DictionaryEntry(EntryType.WORD, "Personal"))
        val json = JSONObject(book.prompt()!!)
        assertEquals(200, json.getJSONArray("words").length())
        assertEquals("Personal", json.getJSONArray("words").getString(0))
        assertEquals(100, json.getJSONArray("corrections").length())
        val full = DictionaryBook(List(200) { DictionaryEntry(EntryType.WORD, "字\\\"".repeat(30) + it) })
        val payload = full.prompt()!!
        assertTrue(payload.toByteArray().size in 7800..8192)
        assertTrue(JSONObject(payload).getJSONArray("words").length() < 200)
    }

    @Test fun oldPeersGetTheOriginalRequestsAndCapabilityMustBeBoolean() {
        val target = TranslationLanguage.entries.first()
        val prompt = DictionaryBook().put(DictionaryEntry(EntryType.CORRECTION, "a", "b")).prompt()
        for (reply in listOf("", "{}", """{"dictionary":"true"}""", """{"dictionary":false}""")) {
            assertEquals(false, capabilitiesHealth(reply).dictionary)
        }
        val current = capabilitiesHealth("""{"dictionary":true,"future":1}""")
        assertEquals(true, current.dictionary)
        assertFalse(current.pronunciations || current.speechDictionary)
        val qwen = capabilitiesHealth("""{"dictionary":true,"pronunciations":true,"speech_dictionary":true}""")
        assertTrue(qwen.pronunciations && qwen.speechDictionary)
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
