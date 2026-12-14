package dev.munia.android

import java.text.Normalizer
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal enum class EntryType(val field: String) {
    WORD("word"), CORRECTION("correction"), PRESET("preset"), READY("readyMade"),
}

internal fun newEntryId() = UUID.randomUUID().toString()

private val uuid = Regex("[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}")
private val unsafe = Regex("[\\p{Cc}\\p{Cs}\\u061c\\u200e\\u200f\\u202a-\\u202e\\u2066-\\u2069]")

internal fun dictionaryText(raw: String, max: Int, optional: Boolean = false): String {
    val text = Normalizer.normalize(raw.trim(), Normalizer.Form.NFC)
    require((optional || text.isNotEmpty()) && text.codePointCount(0, text.length) <= max &&
        !unsafe.containsMatchIn(raw)) { "Check the text and length. Use a single line." }
    return text
}

/** The empty parent is Personal. A ready-made entry stores only its slug and switch. */
internal data class DictionaryEntry(
    val type: EntryType,
    val text: String,
    val extra: String = "",
    val parent: String = "",
    val enabled: Boolean = true,
    val id: String = newEntryId(),
) {
    val isContent get() = type == EntryType.WORD || type == EntryType.CORRECTION

    fun normalized(): DictionaryEntry {
        require(uuid.matches(id) && (parent.isEmpty() || isContent && uuid.matches(parent)))
        return when (type) {
            EntryType.WORD -> copy(text = dictionaryText(text, 100), extra = dictionaryText(extra, 100, true))
            EntryType.CORRECTION -> copy(text = dictionaryText(text, 120), extra = dictionaryText(extra, 120))
            EntryType.PRESET -> copy(text = dictionaryText(text, 40))
            EntryType.READY -> apply { require(text.matches(Regex("[a-z0-9-]{1,100}"))) }
        }
    }

    fun encode(): JSONObject {
        val value = JSONObject()
        if (isContent) value.put("presetId", parent)
        when (type) {
            EntryType.WORD -> value.put("word", text).put("pronunciation", extra)
            EntryType.CORRECTION -> value.put("pattern", text).put("replacement", extra)
            EntryType.PRESET -> value.put("name", text)
            EntryType.READY -> value.put("slug", text)
        }
        if (type != EntryType.WORD) value.put("enabled", enabled)
        return JSONObject().put("id", id).put(type.field, value)
    }

    companion object {
        fun decode(record: JSONObject): DictionaryEntry {
            val id = record.getString("id")
            val type = EntryType.entries.single { record.has(it.field) }
            val value = record.getJSONObject(type.field)
            return DictionaryEntry(type, when (type) {
                EntryType.WORD -> value.getString("word")
                EntryType.CORRECTION -> value.getString("pattern")
                EntryType.PRESET -> value.getString("name")
                EntryType.READY -> value.getString("slug")
            }, when (type) {
                EntryType.WORD -> value.optString("pronunciation")
                EntryType.CORRECTION -> value.getString("replacement")
                else -> ""
            }, value.optString("presetId"), type == EntryType.WORD || value.optBoolean("enabled"), id).normalized()
        }
    }
}

internal data class ReadyDictionary(val slug: String, val name: String, val entries: List<DictionaryEntry>)

internal data class DictionaryBook(val items: List<DictionaryEntry> = emptyList()) {
    val presets = items.filter { it.type == EntryType.PRESET }
    fun setting(slug: String) = items.firstOrNull { it.type == EntryType.READY && it.text == slug }
    fun contents(parent: String) = items.filter { it.isContent && it.parent == parent }

    fun checked(): DictionaryBook {
        require(presets.size <= 50) { "Keep up to 50 presets." }
        require(items.count { it.isContent } <= 5000) { "Keep up to 5,000 words and corrections." }
        val parents = presets.mapTo(mutableSetOf("")) { it.id }
        val ids = mutableSetOf<String>()
        val words = mutableSetOf<Pair<String, String>>()
        val slugs = mutableSetOf<String>()
        var bytes = 0
        for (entry in items) {
            require(ids.add(entry.id) && entry.parent in parents) { "This entry has changed. Try again." }
            if (entry.type == EntryType.WORD) {
                require(words.add(entry.parent to entry.text.lowercase())) { "This word is already in the preset." }
            }
            if (entry.type == EntryType.READY) require(slugs.add(entry.text))
            bytes += entry.text.toByteArray().size + entry.extra.toByteArray().size
        }
        require(bytes <= 1024 * 1024) { "The dictionary is full. Shorten or remove some entries." }
        return this
    }

    fun put(item: DictionaryEntry): DictionaryBook {
        val entry = item.normalized()
        return copy(items = if (items.none { it.id == entry.id }) items + entry
            else items.map { if (it.id == entry.id) entry else it }).checked()
    }

    fun remove(id: String) = copy(items = items.filterNot { it.id == id || it.parent == id })

    fun duplicate(set: ReadyDictionary, name: String): DictionaryBook {
        val preset = DictionaryEntry(EntryType.PRESET, name).normalized()
        return copy(items = items + preset + set.entries.map { it.copy(id = newEntryId(), parent = preset.id) }).checked()
    }

    /** Build this off the recording path. Count the escaped UTF-8 bytes, including separators. */
    fun prompt(ready: List<ReadyDictionary>): String? {
        val words = JSONArray()
        val corrections = JSONArray()
        val json = JSONObject().put("words", words).put("corrections", corrections)
        var bytes = json.toString().toByteArray().size
        val byPreset = items.filter { it.isContent && it.enabled }.groupBy { it.parent }
        val groups = sequence {
            yield(byPreset[""].orEmpty())
            for (preset in presets) if (preset.enabled) yield(byPreset[preset.id].orEmpty())
            for (set in ready) if (setting(set.slug)?.enabled == true) yield(set.entries)
        }
        for (group in groups) for (entry in group) {
            if (!entry.enabled) continue
            val word = entry.type == EntryType.WORD
            val array = if (word) words else corrections
            if (array.length() >= (if (word) 200 else 100)) continue
            val item: Any = if (word) entry.text else JSONObject().put("from", entry.text).put("to", entry.extra)
            val encoded = if (word) JSONObject.quote(entry.text) else item.toString()
            val cost = encoded.toByteArray().size + if (array.length() > 0) 1 else 0
            if (bytes + cost > 8192) continue
            bytes += cost
            array.put(item)
        }
        return if (words.length() + corrections.length() == 0) null else json.toString()
    }
}
