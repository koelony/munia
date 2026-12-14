package dev.munia.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DictionaryProtocolTest {
    private val epoch = "first"
    private val checkpoint = SyncCheckpoint("account", epoch)
    private val word = DictionaryEntry(EntryType.WORD, "Bamboo")
    private val local = DictionaryBook().put(word)

    private fun reply(cursor: Int, vararg records: JSONObject) = JSONObject().put("epoch", epoch)
        .put("revision", cursor.toString()).put("records", JSONArray(records.toList()))

    @Test fun firstUseComparesWithoutUploadingAndOnlyCombinesByChoice() {
        val other = DictionaryEntry(EntryType.WORD, "Finch")
        val api = DictionaryProtocol { method, body ->
            when (method) {
                "GetStatus" -> JSONObject().put("exists", true).put("epoch", epoch)
                "Sync" -> {
                    assertEquals(0, body.getJSONArray("changes").length())
                    assertEquals("0", body.getString("since"))
                    reply(1, other.encode().put("revision", "1"))
                }
                else -> error("Unexpected RPC")
            }
        }
        assertTrue(api.status().getBoolean("exists"))
        val account = api.start(local, "account", epoch, FirstSync.ACCOUNT)
        assertEquals(listOf(other), account.book.items)
        assertFalse(account.needsUpload())
        assertEquals(account.checkpoint, SyncCheckpoint.read(account.checkpoint.encode()))
        assertFalse(account.checkpoint.encode().contains(other.text))
        val both = api.start(local, "account", epoch, FirstSync.COMBINE)
        assertEquals(setOf(word, other), both.book.items.toSet())
        assertTrue(both.needsUpload())
        assertEquals(account.book, api.start(DictionaryBook(), "account", epoch, FirstSync.COMBINE).book)
    }

    @Test fun paginatedImportSendsParentBeforeChildrenAndNeverUploadsCatalogue() {
        val group = DictionaryEntry(EntryType.PRESET, "Work")
        val setting = DictionaryEntry(EntryType.READY, "hk-mtr")
        val all = DictionaryBook(List(500) {
            DictionaryEntry(EntryType.WORD, "Word $it", parent = group.id)
        } + group + setting)
        val batches = mutableListOf<Int>()
        var cursor = 0
        val result = DictionaryProtocol { method, request ->
            assertEquals("Sync", method)
            assertEquals(cursor.toString(), request.getString("since"))
            assertEquals(500, request.getInt("pageSize"))
            val batch = request.getJSONArray("changes")
            batches.add(batch.length())
            if (cursor == 0) {
                assertTrue(batch.getJSONObject(0).has("preset"))
                val ready = batch.getJSONObject(1).getJSONObject("readyMade")
                assertEquals(setOf("slug", "enabled"), ready.keys().asSequence().toSet())
            }
            val records = JSONArray()
            for (i in 0 until batch.length()) {
                val item = batch.getJSONObject(i)
                assertEquals("0", item.remove("baseRevision"))
                records.put(item.put("revision", (++cursor).toString()))
            }
            reply(cursor).put("records", records)
        }.update(all, checkpoint)
        assertEquals(listOf(500, 2), batches)
        assertEquals(502L, result.checkpoint.cursor)
        assertFalse(result.needsUpload())
    }

    @Test fun serverWinsOnStaleDeleteAndLocalEditsDuringTransferSurvive() {
        val before = DictionaryProtocol { _, _ -> reply(1, word.encode().put("revision", "1")) }
            .update(local, checkpoint)
        val newer = word.copy(text = "Finch")
        val response = DictionaryProtocol { _, request ->
            val change = request.getJSONArray("changes").getJSONObject(0)
            assertTrue(change.has("deleted"))
            assertEquals("1", change.getString("baseRevision"))
            reply(2, newer.encode().put("revision", "2"))
        }.update(DictionaryBook(), before.checkpoint)
        assertEquals(newer, response.book.items.single())
        assertFalse(response.needsUpload())
        val edited = local.put(word.copy(text = "Edited"))
        assertEquals(edited, response.rebase(local, edited))
        assertTrue(response.rebase(local, DictionaryBook()).items.isEmpty())
    }

    @Test fun paginatedDuplicatesKeepSmallestIdAndQueueTombstone() {
        val small = word.copy(id = "00000000-0000-4000-8000-000000000001")
        val large = word.copy(text = "BAMBOO", id = "00000000-0000-4000-8000-000000000002")
        val first = DictionaryProtocol { _, request ->
            if (request.getLong("since") == 0L) reply(1, large.encode().put("revision", "1")).put("more", true)
            else reply(2, small.encode().put("revision", "2"))
        }.update(DictionaryBook(), checkpoint)
        assertEquals(small, first.book.items.single())
        assertTrue(first.needsUpload())
        val last = DictionaryProtocol { _, request ->
            val change = request.getJSONArray("changes").getJSONObject(0)
            assertEquals(large.id, change.getString("id"))
            assertTrue(change.has("deleted"))
            reply(3, change.put("revision", "3"))
        }.update(first.book, first.checkpoint)
        assertFalse(last.needsUpload())
    }

    @Test fun canonicalSwitchAndUnknownSlugsSurvive() {
        val option = DictionaryEntry(EntryType.READY, "other-client")
        val canonical = option.copy(id = newEntryId())
        val result = DictionaryProtocol { _, _ -> reply(1, canonical.encode().put("revision", "1")) }
            .update(DictionaryBook().put(option), checkpoint)
        assertEquals(canonical, result.book.items.single())
        assertNull(result.book.prompt(emptyList()))
        assertFalse(result.needsUpload())
    }

    @Test fun resetStopsAndExpiredCursorOnlyRetriesOnceFromZero() {
        assertThrows(DictionaryReset::class.java) {
            DictionaryProtocol { _, _ -> reply(1).put("epoch", "changed") }.update(local, checkpoint)
        }
        val initial = DictionaryProtocol { _, _ -> reply(1, word.encode().put("revision", "1")) }
            .update(local, checkpoint)
        var calls = 0
        val refreshed = DictionaryProtocol { _, request ->
            calls++
            if (request.getLong("since") != 0L) throw FullSyncRequired()
            assertEquals(0, request.getJSONArray("changes").length())
            reply(50)
        }.update(local, initial.checkpoint)
        assertEquals(2, calls)
        assertTrue(refreshed.book.items.isEmpty())
    }

    @Test fun rejectionsLeaveLocalDataPendingAndDeleteIsExplicit() {
        var deleted = false
        val api = DictionaryProtocol { method, _ ->
            if (method == "DeleteAll") {
                deleted = true
                JSONObject()
            } else reply(0).put("rejected", JSONArray().put(JSONObject().put("id", word.id).put("reason", "limit")))
        }
        val result = api.update(local, checkpoint)
        assertEquals("limit", result.rejected)
        assertTrue(result.needsUpload())
        assertEquals(local, result.book)
        assertFalse(deleted)
        api.deleteAll()
        assertTrue(deleted)
    }
}
