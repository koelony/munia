package dev.munia.android

import java.security.MessageDigest
import java.text.Normalizer
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal enum class EntryType(val field: String) {
    WORD("word"), CORRECTION("correction"), PRESET("preset"), READY("readyMade"),
}

internal fun newEntryId() = UUID.randomUUID().toString()

internal fun dictionaryDigest(value: String): String =
    java.util.Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))

internal fun DictionaryEntry.digest() = dictionaryDigest(encode().toString())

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
            EntryType.READY -> copy(text = dictionaryText(text, 100))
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

    fun copyToPersonal(entry: DictionaryEntry): DictionaryBook {
        require(entry.isContent)
        val copy = entry.copy(id = newEntryId(), parent = "").normalized()
        if (copy.type == EntryType.CORRECTION) {
            require(contents("").none { it.type == copy.type && it.text.lowercase() == copy.text.lowercase() }) {
                "Cloud Personal already has a correction for this phrase."
            }
        }
        return put(copy)
    }

    private fun activeEntries() = sequence {
        val byPreset = items.filter { it.isContent && it.enabled }.groupBy { it.parent }
        yieldAll(byPreset[""].orEmpty())
        for (preset in presets) if (preset.enabled) yieldAll(byPreset[preset.id].orEmpty())
    }

    /**
     * The words a speech recognizer should expect, with how the user says them. Limits match
     * desktop: 40 words of up to 40 characters, 400 characters, and 400 more for pronunciations.
     */
    fun speechWords(cloud: DictionaryBook? = null): String? {
        fun clean(text: String) = text.trim().replace(Regex("\\s+"), " ")
            .takeIf { it.isNotEmpty() && it.codePointCount(0, it.length) <= 40 }
        val words = JSONArray()
        val seen = mutableSetOf<String>()
        var size = 0
        var hintSize = 0
        for (entry in activeEntries() + cloud?.activeEntries().orEmpty()) {
            if (entry.type != EntryType.WORD) continue
            val word = clean(entry.text) ?: continue
            if (!seen.add(Normalizer.normalize(word, Normalizer.Form.NFKC).lowercase())) continue
            val added = word.codePointCount(0, word.length) + if (words.length() == 0) 0 else 2
            if (words.length() == 40 || size + added > 400) break
            size += added
            val item = JSONObject().put("word", word)
            val hint = clean(entry.extra)?.takeUnless { it.equals(word, ignoreCase = true) }
            if (hint != null) {
                val hintAdded = hint.codePointCount(0, hint.length) + 3
                if (hintSize + hintAdded <= 400) {
                    hintSize += hintAdded
                    item.put("pronunciation", hint)
                }
            }
            words.put(item)
        }
        return if (words.length() == 0) null else JSONObject().put("words", words).toString()
    }

    /**
     * Each book resolves its own preset IDs. Apply one budget to the local-first result.
     * Pronunciations of the included words get what is left.
     */
    fun prompt(cloud: DictionaryBook? = null): String? {
        val words = JSONArray()
        val corrections = JSONArray()
        val json = JSONObject().put("words", words).put("corrections", corrections)
        var bytes = json.toString().toByteArray().size
        val seen = mutableSetOf<Pair<EntryType, String>>()
        val hints = mutableListOf<JSONObject>()
        // Legacy EntryType.READY records remain readable for sync compatibility but are never
        // injected into prompts because users can no longer manage them in the UI.
        val active = sequence {
            yieldAll(activeEntries())
            if (cloud != null) yieldAll(cloud.activeEntries())
        }
        for (entry in active) {
            // The first enabled rule for a phrase decides its replacement.
            val key = Normalizer.normalize(entry.text, Normalizer.Form.NFKC).trim().lowercase()
            if (!seen.add(entry.type to key)) continue
            val word = entry.type == EntryType.WORD
            val array = if (word) words else corrections
            if (array.length() >= (if (word) 200 else 100)) continue
            val item: Any = if (word) entry.text else JSONObject().put("from", entry.text).put("to", entry.extra)
            val encoded = if (word) JSONObject.quote(entry.text) else item.toString()
            val cost = encoded.toByteArray().size + if (array.length() > 0) 1 else 0
            if (bytes + cost > 8192) continue
            bytes += cost
            array.put(item)
            if (word && entry.extra.isNotBlank()) {
                hints += JSONObject().put("word", entry.text).put("pronunciation", entry.extra)
            }
        }
        bytes += ",\"pronunciations\":[]".length
        val pronunciations = JSONArray()
        for (hint in hints) {
            val cost = hint.toString().toByteArray().size + 1
            if (bytes + cost > 8192) break
            bytes += cost
            pronunciations.put(hint)
        }
        if (pronunciations.length() > 0) json.put("pronunciations", pronunciations)
        return if (words.length() + corrections.length() == 0) null else json.toString()
    }
}
