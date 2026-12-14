package dev.munia.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import java.io.File
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

/** Keep the opaque checkpoint even if the next local edit comes from a build with Cloud off. */
internal data class DictionaryState(val book: DictionaryBook = DictionaryBook(), val checkpoint: String? = null)

/** A single atomic replacement. Don't overwrite an unknown version or a damaged file. */
internal class DictionaryFile(directory: File) {
    private val file = AtomicFile(File(directory, "dictionary.json"))

    fun read(): DictionaryState {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return DictionaryState()
        val data = JSONObject(file.readFully().decodeToString(throwOnInvalidSequence = true))
        return when (val version = data.getInt("version")) {
            1, 2 -> {
                val rows = data.getJSONArray("items")
                val book = DictionaryBook(List(rows.length()) {
                    DictionaryEntry.decode(rows.getJSONObject(it))
                }).checked()
                val checkpoint = if (version == 1) null else data.optString("checkpoint").ifEmpty { null }
                DictionaryState(book, checkpoint)
            }
            else -> error("Unsupported dictionary version")
        }
    }

    fun write(state: DictionaryState) {
        val rows = JSONArray()
        state.book.items.forEach { rows.put(it.encode()) }
        val data = JSONObject().put("version", 2).put("items", rows).put("checkpoint", state.checkpoint)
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
    @Volatile var prompt: String? = null
        private set
    @Volatile var loadFailed = false
        private set

    fun load() = io.execute {
        try {
            ready = readReadyDictionaries(app)
            publish(file.read())
        } catch (_: Exception) {
            loadFailed = true
            notifyObservers()
        }
    }

    private fun publish(value: DictionaryState) {
        prompt = value.book.prompt(ready)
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

    var onLocalEdit: (() -> Unit)? = null

    /** Only a background account worker waits for this transaction. No network work on the disk queue. */
    fun reconcile(transform: (DictionaryState) -> DictionaryState) {
        io.submit {
            val old = checkNotNull(state)
            val next = transform(old)
            if (next != old) {
                file.write(next)
                if (next.book == old.book) state = next else publish(next)
            }
        }.get()
    }

    fun edit(transform: (DictionaryBook) -> DictionaryBook, done: (String?) -> Unit) = io.execute {
        val error = try {
            val old = checkNotNull(state)
            val next = old.copy(book = transform(old.book).checked())
            file.write(next)
            publish(next)
            null
        } catch (e: IllegalArgumentException) {
            e.message ?: "Check the entry and try again."
        } catch (_: Exception) {
            "Couldn’t save the dictionary. Check your storage and try again."
        }
        main.post {
            if (error == null) onLocalEdit?.invoke()
            done(error)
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
