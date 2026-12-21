package dev.munia.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.SystemClock
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

internal const val CLOUD_GATE_TTL_MS = 30 * 60 * 1_000L
internal const val CLOUD_KEEPALIVE_MS = 60_000L
/** Longest wait between automatic redials while the host stays unreachable. */
internal const val CLOUD_REDIAL_MAX_MS = 15 * 60 * 1_000L

internal class CloudGate(private val now: () -> Long) {
    private var key: HealthTarget? = null
    private var expiresAt = 0L

    /** Returns whether a previous successful check covered this exact account and host. */
    fun check(target: HealthTarget, validate: () -> Unit): Boolean {
        val started = now()
        if (key == target && started < expiresAt) return true
        invalidate()
        validate()
        key = target
        expiresAt = started + CLOUD_GATE_TTL_MS
        return false
    }

    fun invalidate() {
        key = null
    }
}

/** The wire protocol carries one ordered request/result stream per admitted session. */
internal class CloudSession(
    private val isOpen: (Long) -> Boolean,
    private val close: (Long) -> Unit,
) {
    private var target: HealthTarget? = null
    private var handle = 0L

    fun reuse(wanted: HealthTarget): Long {
        if (target == wanted && handle != 0L && isOpen(handle)) return handle
        return 0L
    }

    fun install(wanted: HealthTarget, opened: Long) {
        clear()
        target = wanted
        handle = opened
    }

    fun clear(): Boolean {
        if (handle == 0L) return false
        val old = handle
        handle = 0L
        target = null
        close(old)
        return true
    }
}

/**
 * Automatic dials for the always-on session. A dropped session is redialled on the keepalive tick,
 * waiting 1, 2, 4 … up to 15 minutes between failed attempts so an unreachable host costs little.
 * User actions can rearm it immediately. Ambient events respect a known offline host.
 */
internal class WarmDial {
    private var nextAt: Long? = null // null: dial now.
    private var wait = CLOUD_KEEPALIVE_MS
    var offlineUntil: Long? = null
        private set

    fun shouldOpen(now: Long): Boolean {
        val at = nextAt
        if (at != null && now < at) return false
        nextAt = now + wait
        if (offlineUntil != null) offlineUntil = nextAt
        wait = minOf(wait * 2, CLOUD_REDIAL_MAX_MS)
        return true
    }

    fun failed(failure: RelayFailure, now: Long) {
        if (failure in setOf(RelayFailure.HOST_OFFLINE, RelayFailure.UNREACHABLE, RelayFailure.TIMEOUT)) {
            // An explicit take can fail without going through shouldOpen.
            if (nextAt?.let { it <= now || it == Long.MAX_VALUE } != false) {
                nextAt = now + wait
                wait = minOf(wait * 2, CLOUD_REDIAL_MAX_MS)
            }
            offlineUntil = nextAt
        } else {
            offlineUntil = null
        }
    }

    fun ambientWake() {
        if (offlineUntil == null) rearm()
    }

    fun connected() {
        offlineUntil = null
        nextAt = Long.MAX_VALUE
        wait = CLOUD_KEEPALIVE_MS
    }

    /** The open session closed: dial at once, then back off. Returns whether this is news. */
    fun dropped(now: Long): Boolean {
        if (nextAt != Long.MAX_VALUE) return false
        nextAt = now
        return true
    }

    fun rearm() {
        offlineUntil = null
        nextAt = null
        wait = CLOUD_KEEPALIVE_MS
    }
}

/** All cloud requests, warm-up, and native handle disposal run on the same worker. */
internal object CloudInput {
    private val main = Handler(Looper.getMainLooper())
    // Connection policy and preference/OS reads use their own queue so a stalled
    // admission or request never blocks lifecycle events or network recovery.
    private val control by lazy {
        Handler(HandlerThread("Munia cloud lifecycle").apply { start() }.looper)
    }
    val worker = Executors.newSingleThreadExecutor()
    private val gate = CloudGate(SystemClock::elapsedRealtime)
    private val warmDial = WarmDial()
    private data class OfflineCheck(val target: HealthTarget, val at: Long)
    @Volatile private var offlineCheck: OfflineCheck? = null

    fun nextOfflineCheck(target: HealthTarget): Long? =
        offlineCheck?.takeIf { it.target == target }?.at

    private fun failed(target: HealthTarget, error: Throwable) {
        warmDial.failed(RelayFailure.of(error), SystemClock.elapsedRealtime())
        offlineCheck = warmDial.offlineUntil?.let { OfflineCheck(target, it) }
    }

    private fun connected() {
        warmDial.connected()
        offlineCheck = null
    }

    private val session = CloudSession(RelayNative::isOpen, RelayNative::close)
    private var persistentStatus: ((RelayDevice?) -> Unit)? = null
    @Volatile private var wanted = false
    @Volatile private var generation = 0L
    private val maintenanceQueued = AtomicBoolean()
    private var lastRequest = 0L // Worker thread only.
    private val tick = Runnable { observedContext?.let { maintain(it) } }
    private val networkUpdate = Runnable { observedContext?.let { networkChanged(it) } }
    private val screenEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            networkChanged(context)
        }
    }
    private val networkEvents = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = notifyChange()
        override fun onLost(network: Network) = notifyChange()
        override fun onLinkPropertiesChanged(network: Network, links: LinkProperties) = notifyChange()
        private fun notifyChange() {
            control.removeCallbacks(networkUpdate)
            control.postDelayed(networkUpdate, 250)
        }
    }
    private var observedPreferences: SharedPreferences? = null
    private var observedContext: Context? = null
    private val routePreferences = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key in setOf("token", "expired", "selected-host", "use-account-host")) {
            control.post { observedContext?.let { changeRoute(it) } }
        }
    }

    private fun observeAccount(context: Context) {
        if (observedPreferences != null) return
        val app = context.applicationContext
        observedContext = app
        observedPreferences = accountPreferences(app).also {
            it.registerOnSharedPreferenceChangeListener(routePreferences)
        }
        if (!RelayNative.available) return
        app.registerReceiver(screenEvents, IntentFilter(Intent.ACTION_SCREEN_ON), null, control,
            Context.RECEIVER_NOT_EXPORTED)
        app.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkEvents)
    }

    /**
     * Starts the always-on session once the app has a selected Koel Cloud host. The session stays open, with a
     * keepalive each minute, until the host changes or the user signs out; a dropped one is redialled with backoff.
     */
    fun start(context: Context) {
        val app = context.applicationContext
        control.post {
            if (!RelayNative.available) return@post
            observeAccount(app)
            maintain(app)
        }
    }

    /** A voice surface opened or closed. Opening one skips any redial backoff so a take finds a live session. */
    fun setActive(context: Context, @Suppress("UNUSED_PARAMETER") owner: Any, active: Boolean) {
        val app = context.applicationContext
        control.post {
            if (!RelayNative.available) return@post
            observeAccount(app)
            if (active) worker.execute { warmDial.rearm() }
            maintain(app)
        }
    }

    /** Retry from a connection card: skip the redial backoff, dial now, then run [then] on the main thread. */
    fun retry(context: Context, then: () -> Unit) {
        if (!RelayNative.available) {
            main.post(then)
            return
        }
        val app = context.applicationContext
        control.post {
            observeAccount(app)
            // The explicit health probe owns this dial.
            maintain(app, start = false)
            worker.execute {
                warmDial.rearm()
                offlineCheck = null
                main.post(then)
            }
            MuniaLog.i("Cloud retry wanted=$wanted")
        }
    }

    fun setPersistent(context: Context, status: ((RelayDevice?) -> Unit)?) {
        val app = context.applicationContext
        control.post {
            if (!RelayNative.available) return@post
            observeAccount(app)
            persistentStatus = status
            maintain(app)
        }
    }

    private fun publishPersistent(device: RelayDevice?) {
        val status = persistentStatus ?: return
        main.post { status(device) }
    }

    private fun networkChanged(context: Context) {
        RelayNative.networkChanged()
        worker.execute { warmDial.ambientWake() }
        if (wanted) maintain(context)
    }

    /** Keeps the session open whenever a Koel Cloud host is selected; closes it only when none is. */
    private fun maintain(context: Context, start: Boolean = true) {
        val wasWanted = wanted
        wanted = selectedAccountRelay(context) != null
        if (wanted) {
            if (start) warm(context)
            if (!control.hasCallbacks(tick)) control.postDelayed(tick, CLOUD_KEEPALIVE_MS)
        } else {
            control.removeCallbacks(tick)
            if (wasWanted) worker.execute { if (!wanted) close() }
        }
    }

    /** Account preference changes invalidate in-flight admission as well as idle sessions. */
    fun routeChanged(context: Context, warm: Boolean = true) {
        val app = context.applicationContext
        control.post { changeRoute(app, warm) }
    }

    private fun changeRoute(context: Context, warm: Boolean = true) {
        generation++
        publishPersistent(null)
        worker.execute {
            invalidate()
            warmDial.rearm()
            offlineCheck = null
        }
        maintain(context, start = warm)
    }

    private fun warm(context: Context) {
        val app = context.applicationContext
        val device = selectedAccountRelay(app) ?: return
        val target = RelayHealth.origin(app, device)
        val epoch = generation
        if (!maintenanceQueued.compareAndSet(false, true)) return
        worker.execute {
            if (!wanted || epoch != generation) {
                maintenanceQueued.set(false)
                if (wanted) control.post { maintain(app) }
                return@execute
            }
            val existing = session.reuse(target)
            if (existing == 0L && !mayRedial()) {
                maintenanceQueued.set(false)
                return@execute
            }
            val started = SystemClock.elapsedRealtime()
            var path = "unknown"
            val result = runCatching {
                val handle = if (existing != 0L) existing else redial(app, device, target)
                if (!wanted || epoch != generation) throw RelayException("invalid-pairing: input closed")
                if (SystemClock.elapsedRealtime() - lastRequest >= CLOUD_KEEPALIVE_MS) {
                    try {
                        RelayNative.requestTimed(handle, KEEPALIVE, ACCOUNT_GATE_BUDGET_MS)
                    } catch (error: RelayException) {
                        // Older peers ignore the keepalive. Sending it still resets their stream idle timer.
                        if (RelayFailure.of(error) != RelayFailure.HOST_FAILED) throw error
                    }
                    lastRequest = SystemClock.elapsedRealtime()
                }
                path = RelayNative.path(handle)
            }.onFailure {
                if (existing != 0L && epoch == generation) failed(target, it)
                close()
            }
            maintenanceQueued.set(false)
            control.post {
                if (epoch == generation && wanted) {
                    if (result.isSuccess) {
                        publishPersistent(device)
                        main.post { RelayHealth.admitted(target) }
                    } else {
                        publishPersistent(null)
                    }
                } else if (wanted) {
                    maintain(app)
                }
            }
            val outcome = result.exceptionOrNull()?.let { RelayFailure.of(it).kind } ?: "ok"
            MuniaLog.i("Cloud warm path=$path outcome=$outcome total_ms=${SystemClock.elapsedRealtime() - started}")
        }
    }

    /** Runs on [worker], with no live session. Whether the redial backoff allows a dial now. */
    private fun mayRedial(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (warmDial.dropped(now)) MuniaLog.i("Cloud session dropped; redialling")
        return warmDial.shouldOpen(now)
    }

    /** Runs on [worker]. Opens the warm session without a Worker call; the account was admitted at its first dial. */
    private fun redial(app: Context, device: RelayDevice, target: HealthTarget): Long {
        close()
        RelayProbe.enterForeground(reportBusy = false)
        try {
            return openTransport(app, device).also {
                session.install(target, it)
                connected()
            }
        } catch (error: Exception) {
            if (RelayHealth.origin(app, device) == target && selectedAccountRelay(app) == device) {
                failed(target, error)
            }
            RelayProbe.leaveForeground(reportBusy = false)
            throw error
        }
    }

    /** Reuse the existing account endpoint for settings checks and capabilities probes. */
    fun probe(
        app: Context,
        target: HealthTarget,
        capabilities: Boolean,
        explicit: Boolean,
        budget: Long?,
        retry: Boolean,
        reconnecting: () -> Unit,
        done: (Result<JSONObject>) -> Unit,
    ): (() -> Unit)? {
        if (!wanted || target.accountSession == null) return null
        val cancelled = AtomicBoolean()
        val deadline = budget?.let { SystemClock.elapsedRealtime() + it }
        fun remaining() = deadline?.minus(SystemClock.elapsedRealtime()) ?: ACCOUNT_GATE_BUDGET_MS
        worker.execute {
            if (cancelled.get()) return@execute
            if (remaining() <= 0) {
                main.post { if (!cancelled.get()) done(Result.failure(RelayException("timeout: probe expired"))) }
                return@execute
            }
            var sending = false
            val result = runCatching {
                // Passive model and status probes never validate via the Worker. A dropped session is redialled
                // here (within the backoff) so a status check doesn't report offline while a dial would work.
                val handle = if (!explicit) {
                    session.reuse(target).takeIf { it != 0L }
                        ?: target.device?.takeIf { mayRedial() }?.let { redial(app, it, target) }
                        ?: throw RelayException("unreachable: no warm connection")
                } else connect(app, target, retry, ::remaining, ensureCurrent = {
                    if (cancelled.get() || !wanted || remaining() <= 0)
                        throw RelayException("timeout: probe ended")
                }, timing = RelayRequestTiming(), reconnecting = reconnecting)
                val reply = try {
                    sending = true
                    RelayNative.requestTimed(handle, if (capabilities) CAPABILITIES else LOCATORS,
                        remaining().coerceIn(1, ACCOUNT_GATE_BUDGET_MS))
                } catch (error: RelayException) {
                    if (!capabilities || RelayFailure.of(error) != RelayFailure.HOST_FAILED) throw error
                    ""
                }
                lastRequest = SystemClock.elapsedRealtime()
                JSONObject().put("path", RelayNative.path(handle)).put("reply", reply)
            }.onFailure { if (sending || !cancelled.get()) close() }
            main.post { if (!cancelled.get()) done(result) }
        }
        return { cancelled.set(true) }
    }

    /** Runs on [worker]. Native connection failures before a request are safe to retry. */
    fun connect(
        app: Context,
        target: HealthTarget,
        retry: Boolean,
        remaining: () -> Long,
        ensureCurrent: () -> Unit,
        timing: RelayRequestTiming,
        reconnecting: () -> Unit = {},
    ): Long {
        val device = checkNotNull(target.device)
        val epoch = generation
        fun current() {
            ensureCurrent()
            if (epoch != generation || target.accountSession == null ||
                RelayHealth.origin(app, device) != target || SpeechSetup(app).relay != device) {
                throw RelayException("invalid-pairing: account host or network changed")
            }
        }
        fun checkAccount(budget: Long) {
            current()
            val started = SystemClock.elapsedRealtime()
            try {
                val cached = gate.check(target) {
                    timing.accountCached = false
                    fun rpcBudget(): Long {
                        val left = minOf(budget - (SystemClock.elapsedRealtime() - started), remaining())
                        if (left <= 0) throw RelayException("account-offline: account check timed out")
                        return left
                    }
                    requireCurrentAccountSelection(app, device.hostEndpointId, rpcBudget())
                    current()
                }
                if (timing.accountCached == null) timing.accountCached = cached
            } finally {
                timing.accountMillis += SystemClock.elapsedRealtime() - started
            }
        }
        current()
        val existing = session.reuse(target)
        if (existing == 0L) close()
        if (existing != 0L) {
            checkAccount(remaining())
            current()
            if (session.reuse(target) != 0L) {
                timing.reused = true
                return existing
            }
            close()
        }
        RelayProbe.enterForeground(reportBusy = false)
        var opened = 0L
        try {
            opened = openAccountHost(retry, reconnecting, open = { deadline ->
                current()
                if (deadline != null && SystemClock.elapsedRealtime() >= deadline)
                    throw RelayException("account-access: admission timed out")
                checkAccount(minOf(remaining(), deadline?.minus(SystemClock.elapsedRealtime()) ?: Long.MAX_VALUE))
                current()
                val started = SystemClock.elapsedRealtime()
                try {
                    openMultipath(app, device)
                } finally {
                    timing.connectMillis += SystemClock.elapsedRealtime() - started
                }
            }, validateSelection = {
                gate.invalidate()
                checkAccount(it)
            })
            current()
            session.install(target, opened)
            connected()
            lastRequest = SystemClock.elapsedRealtime()
            return opened
        } catch (error: Exception) {
            if (epoch == generation && SpeechSetup(app).relay == device) failed(target, error)
            try {
                if (opened != 0L) RelayNative.close(opened)
            } finally {
                RelayProbe.leaveForeground(reportBusy = false)
            }
            throw error
        }
    }

    private fun openTransport(app: Context, device: RelayDevice): Long =
        RelayNative.openCloud(PhoneIdentity.accountSeed(app), device.hostEndpointId, device.locator,
            bundledRelayCa(app), accountDirectLocators(app, device.hostEndpointId))

    private fun openMultipath(app: Context, device: RelayDevice): Long {
        val host = device.hostEndpointId
        val known = accountDirectLocators(app, host)
        val handle = openTransport(app, device)
        val initialPath = RelayNative.path(handle)
        MuniaLog.i("Cloud admission known_direct=${known != null} initial_path=$initialPath")

        // This authenticated lookup warms host authorization and records hints for future dials.
        // iroh discovers and migrates paths on the same session while input is active.
        val reply = try {
            RelayNative.requestTimed(handle, LOCATORS, ACCOUNT_GATE_BUDGET_MS)
        } catch (error: RelayException) {
            // A legacy host may reject this optional request without breaking the stream.
            val failure = RelayFailure.of(error)
            MuniaLog.i("Cloud locator lookup outcome=${failure.kind}")
            if (failure == RelayFailure.HOST_FAILED) return handle
            RelayNative.close(handle)
            return openTransport(app, device)
        }
        val found = runCatching { RelayDevice.parse(reply) }.getOrNull()
            ?.takeIf { it.hostEndpointId == host }
        if (found == null) {
            MuniaLog.i("Cloud locator lookup outcome=unavailable")
            return handle
        }
        val updated = found.nativeLocators != known
        MuniaLog.i("Cloud locator lookup count=${1 + found.extraLocators.size} tailscale=${found.hasTailnet} updated=$updated")
        rememberAccountLocators(app, found)
        return handle
    }

    fun finished(app: Context, failure: RelayFailure?) {
        lastRequest = SystemClock.elapsedRealtime()
        if (failure != null) {
            if (failure == RelayFailure.ACCOUNT_SESSION || failure == RelayFailure.ACCOUNT_ACCESS) {
                gate.invalidate()
            }
            close()
            control.post {
                publishPersistent(null)
            }
        } else if (!wanted) {
            close()
        }
    }

    private val KEEPALIVE = """{"v":1,"kind":"keepalive"}""".encodeToByteArray()
    private val CAPABILITIES = """{"v":1,"kind":"capabilities"}""".encodeToByteArray()
    private val LOCATORS = """{"v":1,"kind":"locators"}""".encodeToByteArray()

    private fun invalidate() {
        gate.invalidate()
        close()
    }

    private fun close(): Boolean {
        if (!session.clear()) return false
        RelayProbe.leaveForeground(reportBusy = false)
        return true
    }
}
