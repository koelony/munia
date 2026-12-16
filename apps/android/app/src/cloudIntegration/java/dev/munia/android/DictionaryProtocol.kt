package dev.munia.android

import java.util.ArrayDeque
import org.json.JSONArray
import org.json.JSONObject

internal class DictionaryReset : Exception()
internal class FullSyncRequired : Exception()

/** The checkpoint holds fingerprints, never a second copy of private entries. */
internal data class RemoteVersion(val revision: Long, val digest: String)

internal data class SyncCheckpoint(
    val owner: String,
    val epoch: String,
    val cursor: Long = 0,
    val versions: Map<String, RemoteVersion> = emptyMap(),
    val attempted: Map<String, String> = emptyMap(),
) {
    // Persist only fingerprints before sending a write. A lost reply can otherwise resurrect a
    // just-added word deleted while the request was in flight, or undo a subsequent edit.
    fun beforeUpload(book: DictionaryBook): SyncCheckpoint {
        if (attempted.isNotEmpty()) return this
        val writes = mutableMapOf<String, String>()
        val remaining = versions.keys.toMutableSet()
        for (entry in book.items) {
            remaining.remove(entry.id)
            val digest = entry.digest()
            if (versions[entry.id]?.digest != digest) writes[entry.id] = digest
        }
        remaining.forEach { writes[it] = "" }
        return copy(attempted = writes)
    }

    fun encode(): String {
        val rows = JSONObject()
        versions.forEach { (id, version) ->
            rows.put(id, JSONArray().put(version.revision).put(version.digest))
        }
        return JSONObject().put("owner", owner).put("epoch", epoch).put("cursor", cursor)
            .put("versions", rows).put("attempted", JSONObject(attempted)).toString()
    }

    companion object {
        fun read(value: String): SyncCheckpoint {
            val data = JSONObject(value)
            val rows = data.getJSONObject("versions")
            val attempted = data.optJSONObject("attempted") ?: JSONObject()
            return SyncCheckpoint(data.getString("owner"), data.getString("epoch"), data.getLong("cursor"),
                rows.keys().asSequence().associateWith { id ->
                    val row = rows.getJSONArray(id)
                    RemoteVersion(row.getLong(0), row.getString(1))
                }, attempted.keys().asSequence().associateWith { attempted.getString(it) })
        }
    }
}

internal data class SyncResult(val book: DictionaryBook, val checkpoint: SyncCheckpoint, val rejected: String? = null) {
    fun needsUpload() = checkpoint.versions.size != book.items.size ||
        book.items.any { checkpoint.versions[it.id]?.digest != it.digest() }
}

/** A reset invalidates the entire old server snapshot. Quarantine only unsent edits and
 * the parent presets needed to restore them. Old tombstones must not affect the new epoch. */
internal fun CloudDictionary.afterReset(): CloudDictionary {
    val versions = checkpoint?.let { SyncCheckpoint.read(it).versions }.orEmpty()
    val changed = book.items.filter { it.digest() != versions[it.id]?.digest }
    val ids = changed.flatMapTo(mutableSetOf()) { listOf(it.id, it.parent) }
    val entries = book.items.filter { it.id in ids }
    val pending = DictionaryBook(entries).withRecovered(recovery)
    return CloudDictionary(recovery = pending.takeIf { it.items.isNotEmpty() })
}

/** If the user has already recreated an entry, keep their more recent version. */
internal fun DictionaryBook.withRecovered(recovery: DictionaryBook?): DictionaryBook {
    if (recovery == null) return this
    val ids = items.mapTo(mutableSetOf()) { it.id }
    val words = items.filter { it.type == EntryType.WORD }.mapTo(mutableSetOf()) { it.parent to it.text.lowercase() }
    val add = recovery.items.filter { entry ->
        entry.id !in ids && when (entry.type) {
            EntryType.WORD -> (entry.parent to entry.text.lowercase()) !in words
            EntryType.READY -> setting(entry.text) == null
            else -> true
        }
    }
    return DictionaryBook(items + add).checked()
}

/** Pull and push on a separate worker. No network call holds the dictionary store or a voice worker. */
internal class DictionaryProtocol(private val rpc: (String, JSONObject) -> JSONObject) {
    fun deleteAll() { rpc("DeleteAll", JSONObject()) }

    fun start(owner: String): SyncResult {
        val epoch = rpc("GetStatus", JSONObject()).getString("epoch")
        check(epoch.isNotBlank())
        return exchange(DictionaryBook(), SyncCheckpoint(owner, epoch))
    }

    fun update(book: DictionaryBook, checkpoint: SyncCheckpoint): SyncResult {
        if (checkpoint.attempted.isNotEmpty() || checkpoint.cursor == 0L && checkpoint.versions.isNotEmpty()) {
            return rebuild(book, checkpoint)
        }
        return try {
            exchange(book, checkpoint)
        } catch (_: FullSyncRequired) {
            rebuild(book, checkpoint)
        }
    }

    /** Rebuild from a read-only pull before resuming writes. Keep only outstanding cloud edits.
     * An unrelated, newer server edit still wins over a stale delete. */
    private fun rebuild(book: DictionaryBook, prior: SyncCheckpoint): SyncResult {
        val remote = exchange(DictionaryBook(), SyncCheckpoint(prior.owner, prior.epoch))
        val live = book.items.associateBy { it.id }
        val rows = remote.book.items.associateByTo(linkedMapOf()) { it.id }
        val removed = (prior.versions.keys + prior.attempted.keys).filterTo(mutableSetOf()) { id ->
            val server = remote.checkpoint.versions[id]
            id !in live && (server == null || server == prior.versions[id] || server.digest == prior.attempted[id])
        }
        rows.entries.removeAll { it.key in removed || it.value.parent in removed }
        for (entry in book.items) {
            if (entry.id !in prior.attempted && entry.digest() == prior.versions[entry.id]?.digest) continue
            val id = if (entry.type == EntryType.READY) remote.book.setting(entry.text)?.id ?: entry.id else entry.id
            rows[id] = entry.copy(id = id)
        }
        return remote.copy(book = deduplicate(rows.values))
    }

    private fun exchange(book: DictionaryBook, checkpoint: SyncCheckpoint): SyncResult {
        var since = checkpoint.cursor
        val versions = checkpoint.versions
        val rows = book.items.associateByTo(linkedMapOf()) { it.id }
        val pending = ArrayDeque<JSONObject>()
        for ((id, version) in versions) if (!rows.containsKey(id)) {
            pending.add(JSONObject().put("id", id).put("baseRevision", version.revision.toString())
                .put("deleted", JSONObject()))
        }
        // A parent must be admitted before its children, even across the 500-item boundary.
        for (entry in book.items.sortedBy { it.isContent }) {
            val prior = versions[entry.id]
            if (prior == null || prior.digest != entry.digest()) {
                pending.add(entry.encode().put("baseRevision", (prior?.revision ?: 0L).toString()))
            }
        }
        val next = versions.toMutableMap()
        val rejected = mutableMapOf<String, String>()
        val received = linkedMapOf<String, JSONObject>()
        var more = false
        do {
            val batch = JSONArray()
            while (!more && pending.isNotEmpty() && batch.length() < 500) batch.put(pending.removeFirst())
            val response = rpc("Sync", JSONObject().put("since", since.toString()).put("epoch", checkpoint.epoch)
                .put("pageSize", 500).put("changes", batch))
            if (response.getString("epoch") != checkpoint.epoch) throw DictionaryReset()
            val cursor = response.optString("revision", "0").toLong()
            more = response.optBoolean("more")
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
        return SyncResult(deduplicate(rows.values), checkpoint.copy(cursor = since, versions = next),
            rejected.values.firstOrNull())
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
