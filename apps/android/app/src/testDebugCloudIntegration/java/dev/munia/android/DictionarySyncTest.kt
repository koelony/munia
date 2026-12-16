package dev.munia.android

import android.content.Context
import android.os.Looper
import java.io.IOException
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DictionarySyncTest {
    private val app = RuntimeEnvironment.getApplication() as MuniaApp
    private val store = app.dictionary
    private val prefs = app.getSharedPreferences("test-dictionary", Context.MODE_PRIVATE)
    private val calls = CopyOnWriteArrayList<String>()
    private val clock = shadowOf(Looper.getMainLooper())
    private var revision = 0
    private val item = DictionaryEntry(EntryType.WORD, "Bamboo")

    private fun settle(condition: () -> Boolean) {
        repeat(500) {
            clock.idle()
            if (condition()) return
            Thread.sleep(5)
        }
        fail("Dictionary did not settle")
    }

    private fun edit(entry: DictionaryEntry) {
        var saved = false
        store.edit({ it.put(entry) }) { check(it == null); saved = true }
        settle { saved }
    }

    private fun service(method: String, body: JSONObject): JSONObject {
        val reply = JSONObject().put("epoch", "current")
        if (method != "DictionaryService/Sync") return reply
        val changes = body.getJSONArray("changes")
        val records = JSONArray()
        for (i in 0 until changes.length()) {
            val change = changes.getJSONObject(i)
            change.remove("baseRevision")
            records.put(change.put("revision", (++revision).toString()))
        }
        return reply.put("revision", revision.toString()).put("records", records)
    }

    private fun client(reply: (String, JSONObject) -> JSONObject = ::service): DictionarySync {
        settle { store.state != null }
        prefs.edit().putString("username", "first").putString("token", "fixture").commit()
        return DictionarySync(app, store, prefs) { method, body, _ ->
            calls.add(method)
            reply(method, body)
        }.also { it.start() }
    }

    @Test fun optInDebounceForegroundAndPageOpenWithoutPolling() {
        val sync = client()
        edit(item)
        sync.foreground()
        clock.idleFor(Duration.ofMinutes(6))
        assertTrue(calls.isEmpty())
        sync.enable()
        settle { sync.enabled && sync.phase == SyncPhase.IDLE }
        assertEquals(3, calls.size)
        edit(item.copy(text = "Forest"))
        clock.idleFor(Duration.ofMillis(1500))
        edit(item.copy(text = "Grove"))
        clock.idleFor(Duration.ofMillis(1900))
        assertEquals(3, calls.size)
        clock.idleFor(Duration.ofMillis(100))
        settle { calls.size == 4 && sync.phase == SyncPhase.IDLE }
        sync.foreground()
        assertEquals(4, calls.size)
        clock.idleFor(Duration.ofMinutes(6))
        assertEquals(4, calls.size)
        sync.foreground()
        settle { calls.size == 5 && sync.phase == SyncPhase.IDLE }
        val detach = sync.observe {}
        settle { calls.size == 6 && sync.phase == SyncPhase.IDLE }
        detach()
        sync.stop()
        edit(item)
        clock.idleFor(Duration.ofSeconds(5))
        assertEquals(6, calls.size)
        assertEquals(item, store.state!!.book.items.single())
    }

    @Test fun accountChangeAndSessionExpiryDiscardLatePagesAndQueuedUploads() {
        val pending = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val sync = client { method, body ->
            if (method.endsWith("/Sync")) {
                pending.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                returned.countDown()
                JSONObject().put("epoch", "current").put("revision", "1")
                    .put("records", JSONArray().put(item.encode().put("revision", "1")))
            } else service(method, body)
        }
        sync.enable()
        assertTrue(pending.await(5, TimeUnit.SECONDS))
        prefs.edit().clear().putBoolean("expired", true).commit()
        clock.idle()
        assertFalse(sync.enabled)
        prefs.edit().putString("username", "second").putString("token", "other").commit()
        release.countDown()
        assertTrue(returned.await(5, TimeUnit.SECONDS))
        edit(item.copy(text = "Local"))
        clock.idleFor(Duration.ofSeconds(4))
        assertFalse(sync.enabled)
        assertEquals(2, calls.size)
        assertEquals("Local", store.state!!.book.items.single().text)
        assertNull(store.state!!.checkpoint)
    }

    @Test fun offlineRetryAndResetKeepLocalWords() {
        var offline = true
        var reset = false
        val sync = client { method, body ->
            if (offline) throw IOException()
            if (reset) throw DictionaryReset()
            service(method, body)
        }
        edit(item)
        sync.enable()
        settle { sync.phase == SyncPhase.OFFLINE }
        assertFalse(sync.enabled)
        offline = false
        sync.retry()
        settle { sync.phase == SyncPhase.IDLE && sync.enabled }
        reset = true
        sync.observe {}
        settle { sync.phase == SyncPhase.RESET }
        assertFalse(sync.enabled)
        assertEquals(item, store.state!!.book.items.single())
    }

    @Test fun cancellingComparisonAndDeletingTheAccountCopyNeverUpload() {
        val sync = client { method, body -> service(method, body).put("exists", true) }
        edit(item)
        sync.enable()
        settle { sync.phase == SyncPhase.CHOOSE }
        assertEquals(1, sync.comparison!!.count)
        sync.stop()
        assertFalse(sync.enabled)
        sync.delete()
        settle { sync.phase == SyncPhase.DELETED }
        assertEquals(listOf("DictionaryService/GetStatus", "DictionaryService/DeleteAll"), calls)
        assertEquals(item, store.state!!.book.items.single())
    }
}
