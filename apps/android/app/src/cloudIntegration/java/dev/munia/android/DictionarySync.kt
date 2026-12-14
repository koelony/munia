package dev.munia.android

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.edit
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

internal enum class SyncPhase { IDLE, WORKING, CHOOSE, OFFLINE, ERROR, LIMIT, INVALID, RESET, DELETED }
internal enum class SyncAction { ENABLE, UPDATE, DELETE }
internal data class Comparison(val epoch: String, val book: DictionaryBook) {
    val count = book.items.count { it.isContent }
}

private const val OWNER = "dictionary-sync-owner"
private const val LAST_SYNC = "dictionary-last-sync"
private const val RESET = "dictionary-account-reset"
private const val FOREGROUND_INTERVAL = 300_000L

/** No timer for fetching. The only delayed work is the trailing edge of a local edit. */
internal class DictionarySync(
    private val app: Context,
    private val store: DictionaryStore,
    private val prefs: SharedPreferences,
    private val rpc: (String, JSONObject, String) -> JSONObject,
) {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val generation = AtomicLong()
    private val observers = mutableSetOf<() -> Unit>()
    private var lastRequest: Long? = null
    private var started = false
    private var editing = false
    private var action = SyncAction.UPDATE
    private var observedToken = prefs.getString("token", null)
    private val upload = Runnable {
        editing = false
        request()
    }

    var phase = if (prefs.getBoolean(RESET, false)) SyncPhase.RESET else SyncPhase.IDLE
        private set
    var comparison: Comparison? = null
        private set
    val signedIn get() = prefs.contains("token")
    val enabled get() = signedIn && prefs.contains(OWNER) && prefs.getString(OWNER, null) == owner()
    val lastSync get() = prefs.getLong(LAST_SYNC, 0L)

    // The session API's stable account key is username. Display name and email are mutable.
    private fun owner(): String? = prefs.getString("username", null)?.takeIf { it.isNotBlank() }
        ?.let { dictionaryDigest(BuildConfig.KOEL_API_URL + "\u0000" + it) }

    private val accountListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        val token = prefs.getString("token", null)
        if (observedToken != token) {
            observedToken = token
            stop()
        }
    }

    private val network = object : ConnectivityManager.NetworkCallback() {
        private var current: Network? = null
        private var seen = false
        override fun onAvailable(network: Network) {
            val reconnect = seen && current != network
            current = network
            seen = true
            main.post { if (reconnect || phase == SyncPhase.OFFLINE) request() }
        }
        override fun onLost(network: Network) {
            if (current == network) current = null
        }
    }

    fun start() {
        prefs.registerOnSharedPreferenceChangeListener(accountListener)
        app.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network)
        store.onLocalEdit = {
            if (enabled) {
                editing = true
                main.removeCallbacks(upload)
                main.postDelayed(upload, 2000)
            }
        }
        store.observe {
            if (!started && store.state != null) {
                started = true
                request()
            }
        }
    }

    fun foreground() {
        val last = lastRequest
        if (last == null || SystemClock.elapsedRealtime() - last >= FOREGROUND_INTERVAL) request()
    }

    fun observe(listener: () -> Unit): () -> Unit {
        observers.add(listener)
        listener()
        request()
        return { observers.remove(listener) }
    }

    private fun publish(status: SyncPhase) {
        phase = status
        observers.toList().forEach { it() }
    }

    fun stop(reason: SyncPhase = SyncPhase.IDLE) {
        generation.incrementAndGet()
        editing = false
        comparison = null
        main.removeCallbacks(upload)
        prefs.edit {
            remove(OWNER)
            remove(LAST_SYNC)
            putBoolean(RESET, reason == SyncPhase.RESET)
        }
        publish(reason)
    }

    fun enable() = launch(SyncAction.ENABLE)
    fun choose(choice: FirstSync) = launch(SyncAction.ENABLE, choice)
    fun delete() {
        stop()
        launch(SyncAction.DELETE)
    }

    val retryDeletes get() = action == SyncAction.DELETE

    fun retry() {
        when (action) {
            SyncAction.ENABLE -> enable()
            SyncAction.UPDATE -> request()
            SyncAction.DELETE -> delete()
        }
    }

    private fun request(cleanup: Boolean = false) {
        if (started && enabled && phase != SyncPhase.WORKING && !editing) launch(SyncAction.UPDATE, cleanup = cleanup)
    }

    private fun launch(operation: SyncAction, choice: FirstSync? = null, cleanup: Boolean = false) {
        if (phase == SyncPhase.WORKING || !signedIn) return
        val token = prefs.getString("token", null) ?: return
        val account = owner() ?: return publish(SyncPhase.ERROR)
        val initial = store.state ?: return publish(SyncPhase.ERROR)
        val prior = comparison
        comparison = null
        action = operation
        val ticket = generation.incrementAndGet()
        fun active() = generation.get() == ticket && prefs.getString("token", null) == token &&
            owner() == account && (operation != SyncAction.UPDATE || enabled)
        fun checkSession() = check(active())
        val api = DictionaryProtocol { method, request ->
            checkSession()
            rpc("DictionaryService/$method", request, token).also { checkSession() }
        }
        lastRequest = SystemClock.elapsedRealtime()
        publish(SyncPhase.WORKING)
        worker.execute {
            try {
                checkSession()
                if (operation == SyncAction.DELETE) {
                    api.deleteAll()
                    main.post { if (active()) publish(SyncPhase.DELETED) }
                    return@execute
                }
                val result = if (operation == SyncAction.ENABLE) {
                    val confirmed = prior?.takeIf { choice != null && it.book == initial.book }
                    val status = if (confirmed == null) api.status() else null
                    val epoch = confirmed?.epoch ?: checkNotNull(status).getString("epoch")
                    check(epoch.isNotBlank())
                    if (status?.optBoolean("exists") == true && initial.book.items.isNotEmpty()) {
                        main.post {
                            if (active()) {
                                comparison = Comparison(epoch, initial.book)
                                publish(SyncPhase.CHOOSE)
                            }
                        }
                        return@execute
                    }
                    api.start(initial.book, account, epoch, if (confirmed == null) FirstSync.COMBINE else checkNotNull(choice))
                } else {
                    val checkpoint = SyncCheckpoint.read(checkNotNull(initial.checkpoint))
                    if (checkpoint.owner != account) throw DictionaryReset()
                    api.update(initial.book, checkpoint)
                }
                checkSession()
                val time = System.currentTimeMillis()
                val pending = result.needsUpload()
                val encoded = result.checkpoint.encode()
                store.reconcile { latest ->
                    checkSession()
                    DictionaryState(result.rebase(initial.book, latest.book), encoded)
                }
                main.post {
                    if (!active()) return@post
                    prefs.edit {
                        putString(OWNER, account)
                        remove(RESET)
                        if (!pending && result.rejected == null) putLong(LAST_SYNC, time)
                    }
                    val status = when (result.rejected) {
                        null -> if (pending && cleanup) SyncPhase.ERROR else SyncPhase.IDLE
                        "limit" -> SyncPhase.LIMIT
                        else -> SyncPhase.INVALID
                    }
                    publish(status)
                    // Allow one follow-up for a merge or duplicate cleanup. A server that fails
                    // to acknowledge writes must not turn a single event into a polling loop.
                    if (status == SyncPhase.IDLE && (pending || store.state?.book != result.book)) {
                        request(cleanup = pending)
                    }
                }
            } catch (error: Exception) {
                main.post {
                    if (!active()) return@post
                    when (error) {
                        is DictionaryReset -> stop(SyncPhase.RESET)
                        is IOException -> publish(SyncPhase.OFFLINE)
                        is IllegalArgumentException -> publish(SyncPhase.LIMIT)
                        else -> publish(SyncPhase.ERROR)
                    }
                }
            }
        }
    }
}
