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

    private fun edit(entry: DictionaryEntry, owner: String? = null) {
        var saved = false
        store.edit({ it.put(entry) }, owner) { check(it == null); saved = true }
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
        assertEquals(2, calls.size)
        edit(item.copy(text = "Local"))
        clock.idleFor(Duration.ofSeconds(4))
        assertEquals(2, calls.size)
        val owner = checkNotNull(store.activeOwner())
        edit(item.copy(text = "Forest"), owner)
        clock.idleFor(Duration.ofMillis(1500))
        edit(item.copy(text = "Grove"), owner)
        clock.idleFor(Duration.ofMillis(1900))
        assertEquals(2, calls.size)
        clock.idleFor(Duration.ofMillis(100))
        settle { calls.size == 3 && sync.phase == SyncPhase.IDLE }
        sync.foreground()
        assertEquals(3, calls.size)
        clock.idleFor(Duration.ofMinutes(6))
        assertEquals(3, calls.size)
        sync.foreground()
        settle { calls.size == 4 && sync.phase == SyncPhase.IDLE }
        val detach = sync.observe {}
        settle { calls.size == 5 && sync.phase == SyncPhase.IDLE }
        detach()
        sync.stop()
        edit(item)
        clock.idleFor(Duration.ofSeconds(5))
        assertEquals(5, calls.size)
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
        assertTrue(store.state!!.clouds.isEmpty())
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
        assertTrue(sync.enabled)
        offline = false
        sync.refresh()
        settle { sync.phase == SyncPhase.IDLE && sync.enabled }
        reset = true
        sync.observe {}
        settle { sync.phase == SyncPhase.RESET }
        assertFalse(sync.enabled)
        assertEquals(item, store.state!!.book.items.single())
    }

    @Test fun enablingRefreshingAndDeletingNeverUploadOrReplaceLocalEntries() {
        val sync = client { method, body ->
            if (method.endsWith("/Sync")) assertEquals(0, body.getJSONArray("changes").length())
            service(method, body).put("exists", true)
        }
        edit(item)
        sync.enable()
        settle { sync.phase == SyncPhase.IDLE && sync.enabled }
        sync.refresh()
        settle { sync.phase == SyncPhase.IDLE }
        sync.delete()
        settle { sync.phase == SyncPhase.DELETED }
        assertEquals(listOf("DictionaryService/GetStatus", "DictionaryService/Sync",
            "DictionaryService/Sync", "DictionaryService/DeleteAll"), calls)
        assertEquals(item, store.state!!.book.items.single())
        assertTrue(store.state!!.clouds.isEmpty())
    }

    @Test fun switchingAccountsAndDisablingHideCloudImmediatelyAndKeepEachQueue() {
        val sent = CopyOnWriteArrayList<String>()
        val sync = client { method, body ->
            if (method.endsWith("/Sync")) {
                val changes = body.getJSONArray("changes")
                for (i in 0 until changes.length()) sent.add(changes.getJSONObject(i).getString("id"))
            }
            service(method, body)
        }
        val local = item.copy(text = "Device")
        edit(local)
        sync.enable()
        settle { sync.phase == SyncPhase.IDLE }
        val first = checkNotNull(store.activeOwner())
        val before = store.snapshot()
        edit(item, first)
        val capture = store.snapshot()
        assertEquals("""["Device","Bamboo"]""", JSONObject(capture().text!!).getJSONArray("words").toString())
        assertEquals(DictionaryPrompt(DictionaryBook().put(local)), before())
        sync.stop()
        assertEquals(before(), capture())
        assertEquals(DictionaryPrompt(DictionaryBook().put(local)), store.snapshot().invoke())
        sync.refresh()
        clock.idleFor(Duration.ofSeconds(3))
        assertTrue(sent.isEmpty())
        prefs.edit().putString("username", "second").putString("token", "other").commit()
        clock.idle()
        assertFalse(sync.enabled)
        sync.enable()
        settle { sync.phase == SyncPhase.IDLE }
        val second = checkNotNull(store.activeOwner())
        assertNotEquals(first, second)
        assertEquals(DictionaryPrompt(DictionaryBook().put(local)), store.snapshot().invoke())
        assertTrue(store.state!!.cloud(second).book.items.isEmpty())
        val secondWord = DictionaryEntry(EntryType.WORD, "Grove")
        edit(secondWord, second)
        var rejected = false
        store.edit({ error("Must not run") }, first) { rejected = it != null }
        assertTrue(rejected)
        prefs.edit().clear().commit()
        assertEquals(DictionaryPrompt(DictionaryBook().put(local)), store.snapshot().invoke())
        prefs.edit().putString("username", "first").putString("token", "new").commit()
        clock.idle()
        assertFalse(sync.enabled)
        sync.enable()
        settle { sync.phase == SyncPhase.IDLE && sent.size == 1 }
        assertEquals(listOf(item.id), sent)
        assertEquals(before(), capture())
        val saved = DictionaryFile(app.noBackupFilesDir).read()
        assertEquals(listOf(local), saved.book.items)
        assertEquals(listOf(item), saved.cloud(first).book.items)
        assertEquals(listOf(secondWord), saved.cloud(second).book.items)
        sync.delete()
        settle { sync.phase == SyncPhase.DELETED }
        assertFalse(store.state!!.clouds.containsKey(first))
        assertEquals(saved.cloud(second), store.state!!.cloud(second))
        assertEquals(DictionaryPrompt(saved.book), store.snapshot().invoke())
    }

    @Test fun firstOfflineCloudEditsSurviveReenableAndAReadOnlyInitialPull() {
        var offline = true
        val sent = CopyOnWriteArrayList<String>()
        val remote = DictionaryEntry(EntryType.WORD, "Robin")
        val sync = client { method, body ->
            if (offline) throw IOException()
            if (method.endsWith("/Sync")) {
                val changes = body.getJSONArray("changes")
                if (body.getLong("since") == 0L) {
                    assertEquals(0, changes.length())
                    revision = 1
                    return@client service(method, body)
                        .put("records", JSONArray().put(remote.encode().put("revision", "1")))
                }
                for (i in 0 until changes.length()) sent.add(changes.getJSONObject(i).getString("id"))
            }
            service(method, body)
        }
        sync.enable()
        settle { sync.phase == SyncPhase.OFFLINE }
        val owner = checkNotNull(store.activeOwner())
        edit(item, owner)
        sync.stop()
        val local = DictionaryEntry(EntryType.WORD, "Local")
        edit(local)
        offline = false
        sync.enable()
        settle { sync.phase == SyncPhase.IDLE && sent.size == 1 }
        assertEquals(listOf(item.id), sent)
        assertEquals(listOf(remote, item), store.state!!.cloud(owner).book.items)
        assertEquals(listOf(local), store.state!!.book.items)
        assertEquals("""["Local","Robin","Bamboo"]""", JSONObject(store.snapshot().invoke().text!!).getJSONArray("words").toString())
        assertEquals("""{"words":[{"word":"Local"},{"word":"Robin"},{"word":"Bamboo"}]}""", store.snapshot().invoke().speech)
    }

    @Test fun disablingDuringARefreshDropsTheReplyAndRetainsConcurrentEdits() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        var delay = false
        val sync = client { method, body ->
            if (delay) {
                delay = false
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                service(method, body).put("records", JSONArray().put(item.encode().put("revision", "1")))
            } else service(method, body)
        }
        sync.enable()
        settle { sync.phase == SyncPhase.IDLE }
        delay = true
        sync.refresh()
        assertTrue(started.await(5, TimeUnit.SECONDS))
        sync.refresh()
        val owner = checkNotNull(store.activeOwner())
        val pending = DictionaryEntry(EntryType.WORD, "First")
        edit(pending, owner)
        sync.stop()
        edit(DictionaryEntry(EntryType.WORD, "Local"))
        sync.enable()
        release.countDown()
        settle { sync.phase == SyncPhase.IDLE }
        assertEquals(4, calls.size)
        assertEquals(listOf(pending), store.state!!.cloud(owner).book.items)
        assertEquals("Local", store.state!!.book.items.single().text)
    }

    @Test fun lostCreateReplyAndAQueuedDeleteDoNotResurrectTheWord() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sync = client { method, body ->
            when (calls.size) {
                3 -> {
                    assertEquals(item.id, body.getJSONArray("changes").getJSONObject(0).getString("id"))
                    revision = 1
                    started.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    throw IOException()
                }
                4 -> {
                    assertEquals(0, body.getJSONArray("changes").length())
                    service(method, body).put("records", JSONArray().put(item.encode().put("revision", "1")))
                }
                5 -> {
                    val deletion = body.getJSONArray("changes").getJSONObject(0)
                    assertTrue(deletion.has("deleted"))
                    assertEquals("1", deletion.getString("baseRevision"))
                    service(method, body)
                }
                else -> service(method, body)
            }
        }
        sync.enable()
        settle { sync.phase == SyncPhase.IDLE }
        val owner = checkNotNull(store.activeOwner())
        edit(item, owner)
        sync.refresh()
        assertTrue(started.await(5, TimeUnit.SECONDS))
        var removed = false
        store.edit({ it.remove(item.id) }, owner) { check(it == null); removed = true }
        settle { removed }
        release.countDown()
        settle { sync.phase == SyncPhase.OFFLINE }
        val saved = DictionaryFile(app.noBackupFilesDir).read().cloud(owner)
        assertEquals(item.digest(), SyncCheckpoint.read(saved.checkpoint!!).attempted[item.id])
        sync.refresh()
        settle { calls.size == 5 && sync.phase == SyncPhase.IDLE }
        assertTrue(store.state!!.cloud(owner).book.items.isEmpty())
        assertEquals(DictionaryPrompt(), store.snapshot().invoke())
    }

    @Test fun remoteResetQuarantinesPendingChangesUntilTheOwnerExplicitlyRestoresThem() {
        val group = DictionaryEntry(EntryType.PRESET, "Work")
        val pending = DictionaryEntry(EntryType.WORD, "Grove", parent = group.id)
        val sync = client { method, body ->
            when (calls.size) {
                2 -> JSONObject().put("epoch", "current").put("revision", "2")
                    .put("records", JSONArray().put(group.encode().put("revision", "1"))
                        .put(item.encode().put("revision", "2")))
                3 -> throw DictionaryReset()
                5 -> {
                    assertEquals(0, body.getJSONArray("changes").length())
                    service(method, body)
                }
                6 -> {
                    val changes = body.getJSONArray("changes")
                    assertEquals(2, changes.length())
                    assertEquals(group.id, changes.getJSONObject(0).getString("id"))
                    assertEquals(pending.id, changes.getJSONObject(1).getString("id"))
                    service(method, body)
                }
                else -> service(method, body)
            }
        }
        sync.enable()
        settle { sync.phase == SyncPhase.IDLE }
        val owner = checkNotNull(store.activeOwner())
        edit(pending, owner)
        sync.refresh()
        settle { sync.phase == SyncPhase.RESET }
        assertFalse(sync.enabled)
        assertFalse(sync.canRestore)
        val saved = DictionaryFile(app.noBackupFilesDir).read().cloud(owner)
        assertEquals(listOf(group, pending), saved.recovery!!.items)
        assertTrue(saved.book.items.isEmpty())
        sync.enable()
        settle { sync.phase == SyncPhase.IDLE }
        assertTrue(sync.canRestore)
        assertEquals(DictionaryPrompt(), store.snapshot().invoke())
        assertEquals(5, calls.size)
        sync.restore()
        settle { sync.phase == SyncPhase.IDLE && !sync.canRestore }
        assertEquals(6, calls.size)
        assertEquals(listOf(group, pending), store.state!!.cloud(owner).book.items)
        assertTrue(store.state!!.book.items.isEmpty())
    }

    @Test fun failedDeleteIsNeverRetriedByReconnectOrManualRefresh() {
        val sync = client { method, _ ->
            assertTrue(method.endsWith("/DeleteAll"))
            throw IOException()
        }
        sync.delete()
        settle { sync.phase == SyncPhase.OFFLINE }
        assertTrue(sync.retryDeletes)
        sync.refresh()
        sync.foreground()
        clock.idleFor(Duration.ofMinutes(6))
        assertEquals(1, calls.size)
        assertFalse(sync.enabled)
    }
}
