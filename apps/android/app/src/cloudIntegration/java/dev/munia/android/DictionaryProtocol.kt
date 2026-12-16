package dev.munia.android

import java.security.MessageDigest
import java.util.ArrayDeque
import org.json.JSONArray
import org.json.JSONObject

internal class DictionaryReset : Exception()
internal class FullSyncRequired : Exception()

internal fun dictionaryDigest(value: String): String =
    java.util.Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))

private fun DictionaryEntry.digest() = dictionaryDigest(encode().toString())

/** The checkpoint holds fingerprints, never a second copy of private entries. */
internal data class RemoteVersion(val revision: Long, val digest: String)

internal data class SyncCheckpoint(
    val owner: String,
    val epoch: String,
    val cursor: Long = 0,
    val versions: Map<String, RemoteVersion> = emptyMap(),
) {
    fun encode(): String {
        val rows = JSONObject()
        versions.forEach { (id, version) ->
            rows.put(id, JSONArray().put(version.revision).put(version.digest))
        }
        return JSONObject().put("owner", owner).put("epoch", epoch).put("cursor", cursor)
            .put("versions", rows).toString()
    }

    companion object {
        fun read(value: String): SyncCheckpoint {
            val data = JSONObject(value)
            val rows = data.getJSONObject("versions")
            return SyncCheckpoint(data.getString("owner"), data.getString("epoch"), data.getLong("cursor"),
                rows.keys().asSequence().associateWith { id ->
                    val row = rows.getJSONArray(id)
                    RemoteVersion(row.getLong(0), row.getString(1))
                })
        }
    }
}

internal enum class FirstSync { COMBINE, ACCOUNT }
internal data class SyncResult(val book: DictionaryBook, val checkpoint: SyncCheckpoint, val rejected: String? = null) {
    fun needsUpload() = checkpoint.versions.size != book.items.size ||
        book.items.any { checkpoint.versions[it.id]?.digest != it.digest() }
}

/** Pull and push on a separate worker. No network call holds the dictionary store or a voice worker. */
internal class DictionaryProtocol(private val rpc: (String, JSONObject) -> JSONObject) {
    fun status(): JSONObject = rpc("GetStatus", JSONObject())
    fun deleteAll() { rpc("DeleteAll", JSONObject()) }

    fun start(local: DictionaryBook, owner: String, epoch: String, choice: FirstSync): SyncResult {
        val remote = exchange(DictionaryBook(), SyncCheckpoint(owner, epoch), full = true)
        if (choice == FirstSync.ACCOUNT || local.items.isEmpty()) return remote

        // Keep the account's canonical ID for switches and previously synced records. A newly
        // created local item has its own UUID. Never duplicate the contents of a bundled set.
        val rows = remote.book.items.associateByTo(linkedMapOf()) { it.id }
        for (entry in local.items) {
            val id = if (entry.type == EntryType.READY) remote.book.setting(entry.text)?.id ?: entry.id else entry.id
            rows[id] = entry.copy(id = id)
        }
        return remote.copy(book = deduplicate(rows.values))
    }

    fun update(local: DictionaryBook, checkpoint: SyncCheckpoint): SyncResult = try {
        exchange(local, checkpoint, full = false)
    } catch (_: FullSyncRequired) {
        exchange(local, checkpoint, full = true)
    }

    private fun exchange(local: DictionaryBook, checkpoint: SyncCheckpoint, full: Boolean): SyncResult {
        var since = if (full) 0L else checkpoint.cursor
        val versions = checkpoint.versions
        val rows = local.items.associateByTo(linkedMapOf()) { it.id }
        val pending = ArrayDeque<JSONObject>()
        for ((id, version) in versions) if (!rows.containsKey(id)) {
            pending.add(JSONObject().put("id", id).put("baseRevision", version.revision.toString())
                .put("deleted", JSONObject()))
        }
        // A parent must be admitted before its children, even across the 500-item boundary.
        for (entry in local.items.sortedBy { it.isContent }) {
            val prior = versions[entry.id]
            if (prior == null || prior.digest != entry.digest()) {
                pending.add(entry.encode().put("baseRevision", (prior?.revision ?: 0L).toString()))
            }
        }
        val next = if (full) mutableMapOf() else versions.toMutableMap()
        val rejected = mutableMapOf<String, String>()
        val received = linkedMapOf<String, JSONObject>()
        do {
            val batch = JSONArray()
            while (pending.isNotEmpty() && batch.length() < 500) batch.put(pending.removeFirst())
            val response = rpc("Sync", JSONObject().put("since", since.toString()).put("epoch", checkpoint.epoch)
                .put("pageSize", 500).put("changes", batch))
            if (response.getString("epoch") != checkpoint.epoch) throw DictionaryReset()
            val cursor = response.optString("revision", "0").toLong()
            val more = response.optBoolean("more")
            check(cursor >= since && (!more || cursor > since || batch.length() > 0))
            since = cursor
            val failures = response.optJSONArray("rejected") ?: JSONArray()
            for (i in 0 until failures.length()) {
                val failure = failures.getJSONObject(i)
                rejected[failure.getString("id")] = failure.getString("reason")
            }
            val records = response.optJSONArray("records") ?: JSONArray()
            for (i in 0 until records.length()) {
                val record = records.getJSONObject(i)
                val id = record.getString("id")
                if (record.getLong("revision") > (received[id]?.getLong("revision") ?: 0L)) received[id] = record
            }
        } while (more || pending.isNotEmpty())

        // Only reconcile after the last page. A preset and its children can arrive on different pages.
        if (full) rows.keys.removeAll { it in versions && it !in received && it !in rejected }
        for ((id, record) in received) {
            if (record.has("deleted")) {
                next.remove(id)
                if (id !in rejected) rows.remove(id)
            } else {
                val entry = DictionaryEntry.decode(record)
                next[id] = RemoteVersion(record.getLong("revision"), entry.digest())
                if (id in rejected) continue
                if (entry.type == EntryType.READY) {
                    rows.values.removeAll { it.type == EntryType.READY && it.text == entry.text && it.id != id }
                }
                rows[id] = entry
            }
        }
        val book = deduplicate(rows.values)
        return SyncResult(book, checkpoint.copy(cursor = since, versions = next), rejected.values.firstOrNull())
    }
}

internal fun deduplicate(items: Collection<DictionaryEntry>): DictionaryBook {
    val smallest = mutableMapOf<Pair<String, String>, String>()
    fun key(entry: DictionaryEntry) = entry.parent to entry.text.lowercase()
    for (entry in items) if (entry.type == EntryType.WORD) {
        val key = key(entry)
        smallest[key] = minOf(smallest[key] ?: entry.id, entry.id)
    }
    return DictionaryBook(items.filter { it.type != EntryType.WORD || it.id == smallest[key(it)] }).checked()
}

/** Preserve edits, including deletions, that happened while a reply was in flight. */
internal fun SyncResult.rebase(before: DictionaryBook, current: DictionaryBook): DictionaryBook {
    if (before == current) return book
    val base = before.items.associateBy { it.id }
    val edited = current.items.associateBy { it.id }
    val rows = book.items.associateByTo(linkedMapOf()) { it.id }
    val removed = base.keys - edited.keys
    rows.entries.removeAll { it.key in removed || it.value.parent in removed }
    for ((id, entry) in edited) if (base[id] != entry) {
        val canonical = if (entry.type == EntryType.READY) book.setting(entry.text)?.id ?: id else id
        rows[canonical] = entry.copy(id = canonical)
    }
    return deduplicate(rows.values)
}
