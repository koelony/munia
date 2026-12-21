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
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

internal enum class SyncPhase { IDLE, WORKING, OFFLINE, ERROR, LIMIT, INVALID, RESET, DELETED }

private const val LAST_SYNC = "dictionary-last-sync"
private const val RESET = "dictionary-account-reset"
private const val FOREGROUND_INTERVAL = 300_000L

/** No timer for fetching. The only delayed work is the trailing edge of a cloud edit. */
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
    @Volatile private var observedToken = prefs.getString("token", null)
    @Volatile private var observedUser = prefs.getString("username", null)
    private val upload = Runnable {
        editing = false
        request()
    }

    var phase = if (prefs.getBoolean(RESET, false)) SyncPhase.RESET else SyncPhase.IDLE
        private set
    var retryDeletes = false
        private set
    val signedIn get() = prefs.contains("token")
    val enabled get() = activeOwner() != null
    val canRestore get() = activeOwner()?.let { store.state?.clouds?.get(it)?.recovery } != null
    val lastSync get() = prefs.getLong(LAST_SYNC, 0L)

    // The session API's stable account key is username. Display name and email are mutable.
    private fun owner(): String? = observedUser?.takeIf { it.isNotBlank() }
        ?.let { dictionaryDigest(BuildConfig.KOEL_API_URL + "\u0000" + it) }

    private fun activeOwner(): String? {
        val saved = prefs.all
        val bound = saved[DICTIONARY_OWNER] as? String ?: return null
        return bound.takeIf { saved["token"] != null && saved["token"] == observedToken &&
            saved["username"] == observedUser && bound == owner() }
    }

    private val accountListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        val token = prefs.getString("token", null)
        val user = prefs.getString("username", null)
        if (observedToken != token || observedUser != user) {
            observedToken = token
            observedUser = user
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
        store.activeOwner = ::activeOwner
        store.accountChanged()
        store.onCloudEdit = { account ->
            if (account == activeOwner()) {
                editing = true
                prefs.edit { remove(LAST_SYNC) }
                main.removeCallbacks(upload)
                main.postDelayed(upload, 2000)
                if (phase == SyncPhase.IDLE) publish(SyncPhase.IDLE)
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
        retryDeletes = false
        main.removeCallbacks(upload)
        prefs.edit {
            remove(DICTIONARY_OWNER)
            remove(LAST_SYNC)
            putBoolean(RESET, reason == SyncPhase.RESET)
        }
        store.accountChanged()
        publish(reason)
    }

    fun enable() {
        if (!signedIn || enabled || phase == SyncPhase.WORKING) return
        val account = owner() ?: return publish(SyncPhase.ERROR)
        retryDeletes = false
        prefs.edit {
            putString(DICTIONARY_OWNER, account)
            remove(RESET)
        }
        store.accountChanged()
        refresh()
    }

    fun delete() {
        if (!signedIn || phase == SyncPhase.WORKING) return
        stop()
        launch(delete = true)
    }

    fun refresh() {
        if (!enabled || phase == SyncPhase.WORKING) return
        editing = false
        main.removeCallbacks(upload)
        request()
    }

    fun restore() {
        if (canRestore && phase != SyncPhase.WORKING) launch(restore = true)
    }

    private fun request(cleanup: Boolean = false) {
        if (started && enabled && phase != SyncPhase.WORKING && !editing) launch(cleanup = cleanup)
    }

    private fun launch(delete: Boolean = false, cleanup: Boolean = false, restore: Boolean = false) {
        val token = observedToken ?: return
        val account = owner() ?: return publish(SyncPhase.ERROR)
        if (store.state == null) return publish(SyncPhase.ERROR)
        retryDeletes = delete
        val ticket = generation.incrementAndGet()
        fun active() = generation.get() == ticket && prefs.getString("token", null) == token &&
            prefs.getString("username", null) == observedUser && (delete || activeOwner() == account)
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
                if (delete) {
                    api.deleteAll()
                    store.reconcile { latest ->
                        checkSession()
                        latest.copy(clouds = latest.clouds - account)
                    }
                    main.post { if (active()) publish(SyncPhase.DELETED) }
                    return@execute
                }

                // Drain earlier taps, then snapshot only this account. Journal writes before the
                // network call so cancellation, a lost response and process death are equivalent.
                lateinit var initial: CloudDictionary
                store.reconcile { latest ->
                    checkSession()
                    val cloud = latest.cloud(account)
                    initial = if (restore) cloud.copy(book = cloud.book.withRecovered(cloud.recovery), recovery = null)
                        else cloud
                    if (restore) latest.withCloud(account, initial) else latest
                }
                val checkpoint = initial.checkpoint?.let(SyncCheckpoint::read)
                val result = try {
                    if (checkpoint == null) api.start(account) else {
                        check(checkpoint.owner == account)
                        val journal = checkpoint.beforeUpload(initial.book)
                        if (journal != checkpoint) {
                            val encoded = journal.encode()
                            store.reconcile { latest ->
                                checkSession()
                                latest.withCloud(account, latest.cloud(account).copy(checkpoint = encoded))
                            }
                        }
                        api.update(initial.book, checkpoint)
                    }
                } catch (_: DictionaryReset) {
                    store.reconcile { latest ->
                        checkSession()
                        val reset = latest.cloud(account).afterReset()
                        if (reset.recovery == null) latest.copy(clouds = latest.clouds - account)
                        else latest.withCloud(account, reset)
                    }
                    main.post { if (active()) stop(SyncPhase.RESET) }
                    return@execute
                }
                val encoded = result.checkpoint.encode()
                var pending = false
                var edited = false
                store.reconcile { latest ->
                    checkSession()
                    val current = latest.cloud(account).book
                    edited = current != initial.book
                    // On the very first pull, any existing cloud entries were authored offline.
                    val merged = result.rebase(if (checkpoint == null) DictionaryBook() else initial.book, current)
                    pending = result.copy(book = merged).needsUpload()
                    latest.withCloud(account, initial.copy(book = merged, checkpoint = encoded))
                }
                main.post {
                    if (!active()) return@post
                    if (!pending && !editing && result.rejected == null) {
                        prefs.edit { putLong(LAST_SYNC, System.currentTimeMillis()) }
                    }
                    val status = when (result.rejected) {
                        null -> if (pending && cleanup && !edited) SyncPhase.ERROR else SyncPhase.IDLE
                        "limit" -> SyncPhase.LIMIT
                        else -> SyncPhase.INVALID
                    }
                    publish(status)
                    // Bound retries for unacknowledged writes. Newly authored edits still get
                    // their own trailing-edge request, even when a slow reply outlasted it.
                    if (status == SyncPhase.IDLE && pending) request(cleanup = !edited)
                }
            } catch (error: Exception) {
                main.post {
                    if (!active()) return@post
                    when (if (error is ExecutionException) error.cause else error) {
                        is IOException -> publish(SyncPhase.OFFLINE)
                        is IllegalArgumentException -> publish(SyncPhase.LIMIT)
                        else -> publish(SyncPhase.ERROR)
                    }
                }
            }
        }
    }
}
