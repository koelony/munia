package dev.munia.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import java.io.File
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

internal const val DICTIONARY_OWNER = "dictionary-sync-owner"

/** An absent checkpoint means this account has never finished its first pull. */
internal data class CloudDictionary(
    val book: DictionaryBook = DictionaryBook(),
    val checkpoint: String? = null,
    // Unsent changes from a remotely deleted epoch are never used or uploaded automatically.
    val recovery: DictionaryBook? = null,
)

internal data class DictionaryState(
    val book: DictionaryBook = DictionaryBook(),
    val clouds: Map<String, CloudDictionary> = emptyMap(),
) {
    fun cloud(owner: String) = clouds[owner] ?: CloudDictionary()
    fun forEditing(owner: String?) = if (owner == null) book else cloud(owner).book
    fun withCloud(owner: String, value: CloudDictionary) = copy(clouds = clouds + (owner to value))
}

private fun JSONObject.book(): DictionaryBook {
    val rows = getJSONArray("items")
    return DictionaryBook(List(rows.length()) { DictionaryEntry.decode(rows.getJSONObject(it)) }).checked()
}

private fun DictionaryBook.rows() = JSONArray().also { rows -> items.forEach { rows.put(it.encode()) } }

/** A single atomic replacement. Don't overwrite an unknown version or a damaged file. */
internal class DictionaryFile(directory: File) {
    private val file = AtomicFile(File(directory, "dictionary.json"))

    fun read(legacyOwner: String? = null): DictionaryState {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return DictionaryState()
        val data = JSONObject(file.readFully().decodeToString(throwOnInvalidSequence = true))
        return when (data.getInt("version")) {
            1 -> DictionaryState(data.book())
            2 -> {
                val checkpoint = data.optString("checkpoint").ifEmpty { return DictionaryState(data.book()) }
                // Persist the split before an account change can change how v2 would be interpreted.
                migrate(data.book(), checkpoint, legacyOwner).also(::write)
            }
            3 -> {
                val clouds = data.getJSONObject("clouds")
                DictionaryState(data.book(), clouds.keys().asSequence().associateWith { owner ->
                    val value = clouds.getJSONObject(owner)
                    val checkpoint = value.optString("checkpoint").ifEmpty { null }
                    if (checkpoint != null) require(JSONObject(checkpoint).getString("owner") == owner)
                    CloudDictionary(value.book(), checkpoint, value.optJSONObject("recovery")?.book())
                })
            }
            else -> error("Unsupported dictionary version")
        }
    }

    private fun migrate(book: DictionaryBook, checkpoint: String, active: String?): DictionaryState {
        val data = JSONObject(checkpoint)
        val owner = data.getString("owner")
        require(owner.isNotBlank())
        val versions = data.getJSONObject("versions")
        // The enabled v2 book includes unsent edits and absences representing queued deletes.
        if (active == owner) return DictionaryState().withCloud(owner, CloudDictionary(book, checkpoint))

        // v2 kept its old checkpoint after disabling sync. Never upload subsequent device edits
        // or infer account deletions from missing rows. Keep confirmed rows private to their owner.
        val (cached, local) = book.items.partition { entry ->
            versions.optJSONArray(entry.id)?.getString(1) == entry.digest()
        }
        // A renamed preset and its children can now belong to different lists. Keep both
        // groups intact offline without leaking the name across lists. A read-only pull
        // replaces the temporary cloud name with the original before sending any changes.
        fun regroup(rows: List<DictionaryEntry>, name: String): DictionaryBook {
            val parents = rows.mapTo(mutableSetOf("")) { it.id }
            val missing = rows.mapTo(mutableSetOf()) { it.parent } - parents
            return DictionaryBook(rows + book.presets.filter { it.id in missing }.map { it.copy(text = name) }).checked()
        }
        val retained = regroup(cached, "Cloud preset")
        val known = JSONObject()
        retained.items.forEach { entry ->
            val revision = versions.getJSONArray(entry.id).getLong(0)
            known.put(entry.id, JSONArray().put(revision).put(entry.digest()))
        }
        val refresh = data.put("versions", known).put("cursor", 0).toString()
        return DictionaryState(regroup(local, "Local preset"))
            .withCloud(owner, CloudDictionary(retained, refresh))
    }

    fun write(state: DictionaryState) {
        val clouds = JSONObject()
        state.clouds.forEach { (owner, cloud) ->
            val value = JSONObject().put("items", cloud.book.rows()).put("checkpoint", cloud.checkpoint)
            cloud.recovery?.let { value.put("recovery", JSONObject().put("items", it.rows())) }
            clouds.put(owner, value)
        }
        val data = JSONObject().put("version", 3).put("items", state.book.rows()).put("clouds", clouds)
        val stream = file.startWrite()
        try {
            stream.write(data.toString().toByteArray())
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }
}

private data class DictionaryPrompts(val local: String?, val owner: String?, val combined: String?)

/** This queue is for disk operations only. The recording path just reads a prepared string. */
internal class DictionaryStore(private val app: Context) {
    private val file = DictionaryFile(app.noBackupFilesDir)
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val observers = mutableSetOf<() -> Unit>()
    @Volatile var state: DictionaryState? = null
        private set
    @Volatile var ready: List<ReadyDictionary> = emptyList()
        private set
    @Volatile private var prompts = DictionaryPrompts(null, null, null)
    @Volatile var activeOwner: () -> String? = { null }
    @Volatile private var session = Any()
    /** Freeze both lists at capture. A later logout or opt-out can still revoke the cloud part. */
    fun snapshot(): () -> String? {
        val capturedSession = session
        val saved = prompts
        val owner = activeOwner()
        if (owner == null || owner != saved.owner) return { saved.local }
        return { if (capturedSession === session && owner == activeOwner()) saved.combined else saved.local }
    }
    @Volatile var loadFailed = false
        private set

    fun load() {
        val legacyOwner = app.getSharedPreferences("account-dev", Context.MODE_PRIVATE).getString(DICTIONARY_OWNER, null)
        io.execute {
            try {
                ready = readReadyDictionaries(app)
                publish(file.read(legacyOwner))
            } catch (_: Exception) {
                loadFailed = true
                notifyObservers()
            }
        }
    }

    fun accountChanged() {
        session = Any()
        observers.toList().forEach { it() }
        io.execute { state?.let(::publish) }
    }

    private fun publish(value: DictionaryState) {
        val owner = activeOwner()
        val local = value.book.prompt(ready)
        val cloud = owner?.let { value.clouds[it]?.book }
        prompts = DictionaryPrompts(local, owner, if (cloud == null) local else value.book.prompt(ready, cloud))
        state = value
        loadFailed = false
        notifyObservers()
    }

    private fun notifyObservers() {
        main.post { observers.toList().forEach { it() } }
    }

    fun observe(observer: () -> Unit): () -> Unit {
        observers.add(observer)
        observer()
        return { observers.remove(observer) }
    }

    var onCloudEdit: ((String) -> Unit)? = null

    /** Only a background account worker waits for this transaction. No network work on the disk queue. */
    fun reconcile(transform: (DictionaryState) -> DictionaryState) {
        io.submit {
            val old = checkNotNull(state)
            val next = transform(old)
            if (next != old) {
                file.write(next)
                publish(next)
            }
        }.get()
    }

    /** Bind the destination at the tap. A later logout must neither lose the edit nor redirect it. */
    fun edit(
        transform: (DictionaryBook) -> DictionaryBook,
        owner: String? = null,
        done: (String?) -> Unit,
    ) {
        if (owner != null && owner != activeOwner()) return done("Reopen the cloud dictionary to edit it.")
        io.execute {
            val error = try {
                val old = checkNotNull(state)
                val book = transform(old.forEditing(owner)).checked()
                val next = if (owner == null) old.copy(book = book)
                    else old.withCloud(owner, old.cloud(owner).copy(book = book))
                file.write(next)
                publish(next)
                null
            } catch (e: IllegalArgumentException) {
                e.message ?: "Check the entry and try again."
            } catch (_: Exception) {
                "Couldn’t save the dictionary. Check your storage and try again."
            }
            main.post {
                if (error == null && owner != null) onCloudEdit?.invoke(owner)
                done(error)
            }
        }
    }
}

internal fun readReadyDictionaries(app: Context) = listOf(
    "hk-places" to "Hong Kong places",
    "hk-mtr" to "MTR stations",
    "tech-terms" to "Tech terms",
).map { (slug, name) ->
    val set = app.assets.open("dictionaries/$slug.json").bufferedReader().use { JSONObject(it.readText()) }
    val words = set.getJSONArray("words")
    require(set.getString("slug") == slug && words.length() in 1..100 && set.getJSONArray("corrections").length() == 0)
    ReadyDictionary(slug, name, List(words.length()) {
        DictionaryEntry(EntryType.WORD, words.getString(it)).normalized()
    })
}
