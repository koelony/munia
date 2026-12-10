package dev.munia.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.PowerManager
import android.os.SystemClock
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

internal const val ACCOUNT_GATE_BUDGET_MS = 5_000L
internal const val CLOUD_GATE_TTL_MS = 30 * 60 * 1_000L
internal const val CLOUD_RECENT_USE_MS = 10 * 60 * 1_000L
internal const val CLOUD_KEEPALIVE_MS = 60_000L

/** Screen and input state use elapsed time so the screen-off grace can include deep sleep. */
internal class CloudConnectionLifetime {
    private var lastInput: Long? = null
    private var screenOffAt: Long? = null

    fun used(now: Long) { lastInput = now }
    fun forgetInput() { lastInput = null }
    fun screenGraceExpired(now: Long): Boolean =
        screenOffAt?.let { now - it >= CLOUD_RECENT_USE_MS } == true

    fun screenChanged(interactive: Boolean, now: Long, inputActive: Boolean) {
        if (interactive) {
            if (screenOffAt != null && lastInput != null) used(now)
            screenOffAt = null
        } else if (screenOffAt == null) {
            if (!inputActive && lastInput?.let { now - it >= CLOUD_RECENT_USE_MS } == true) forgetInput()
            screenOffAt = now
        }
    }

    fun deadline(now: Long, inputActive: Boolean, persistent: Boolean): Long? {
        if (persistent) return Long.MAX_VALUE
        val last = lastInput ?: return null
        val off = screenOffAt
        if (off != null) return (off + CLOUD_RECENT_USE_MS).takeIf { now < it }
        if (inputActive) return Long.MAX_VALUE
        val deadline = last + CLOUD_RECENT_USE_MS
        if (now >= deadline) {
            forgetInput()
            return null
        }
        return deadline
    }
}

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

/** One passive dial per route/network event. An idle tick only reuses a live transport. */
internal class WarmDial {
    private var tried = false

    fun shouldOpen(): Boolean {
        if (tried) return false
        tried = true
        return true
    }

    fun rearm() { tried = false }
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
    private val session = CloudSession(RelayNative::isOpen, RelayNative::close)
    private val owners = mutableSetOf<Any>() // Lifecycle thread only.
    private val lifetime = CloudConnectionLifetime()
    private var persistentStatus: ((RelayDevice?) -> Unit)? = null
    @Volatile private var wanted = false
    @Volatile private var generation = 0L
    private val maintenanceQueued = AtomicBoolean()
    private var lastRequest = 0L // Worker thread only.
    private val tick = Runnable { observedContext?.let { updateLifetime(it) } }
    private val networkUpdate = Runnable { observedContext?.let { networkChanged(it) } }
    private val screenEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val interactive = intent.action == Intent.ACTION_SCREEN_ON
            val now = SystemClock.elapsedRealtime()
            if (interactive && persistentStatus == null && lifetime.screenGraceExpired(now)) {
                worker.execute { close() }
            }
            lifetime.screenChanged(interactive, now, owners.isNotEmpty())
            if (interactive) RelayNative.networkChanged()
            updateLifetime(context)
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
        if (!BuildConfig.DEBUG || observedPreferences != null) return
        val app = context.applicationContext
        observedContext = app
        observedPreferences = accountPreferences(app).also {
            it.registerOnSharedPreferenceChangeListener(routePreferences)
        }
        if (!RelayNative.available) return
        lifetime.screenChanged(app.getSystemService(PowerManager::class.java).isInteractive,
            SystemClock.elapsedRealtime(), owners.isNotEmpty())
        app.registerReceiver(screenEvents, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }, null, control, Context.RECEIVER_NOT_EXPORTED)
        app.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkEvents)
    }

    class Timing {
        var reused = false
        var accountCached: Boolean? = null
        var accountMillis = 0L
        var connectMillis = 0L
    }

    fun setActive(context: Context, owner: Any, active: Boolean) {
        if (!BuildConfig.DEBUG) return
        val app = context.applicationContext
        control.post {
            if (!RelayNative.available || (!active && owner !in owners)) return@post
            observeAccount(app)
            if (active) owners.add(owner) else owners.remove(owner)
            if (selectedAccountRelay(app) != null) lifetime.used(SystemClock.elapsedRealtime())
            updateLifetime(app)
        }
    }

    /**
     * Retry from a connection card. A session dropped without a network change (a lift, a tunnel) is never
     * redialled by the warm-up, and after ten idle minutes it is not wanted at all. Mark it used, let the warm
     * dial try again, then run [then] on the main thread.
     */
    fun retry(context: Context, then: () -> Unit) {
        if (!BuildConfig.DEBUG || !RelayNative.available) {
            main.post(then)
            return
        }
        val app = context.applicationContext
        control.post {
            observeAccount(app)
            if (selectedAccountRelay(app) != null) lifetime.used(SystemClock.elapsedRealtime())
            worker.execute { warmDial.rearm() }
            updateLifetime(app)
            MuniaLog.i("Cloud retry wanted=$wanted")
            main.post(then)
        }
    }

    fun setPersistent(context: Context, status: ((RelayDevice?) -> Unit)?) {
        if (!BuildConfig.DEBUG) return
        val app = context.applicationContext
        control.post {
            if (!RelayNative.available) return@post
            observeAccount(app)
            persistentStatus = status
            updateLifetime(app)
        }
    }

    fun disconnect(context: Context) {
        if (!BuildConfig.DEBUG) return
        val app = context.applicationContext
        control.post {
            lifetime.forgetInput()
            changeRoute(app, warm = false)
        }
    }

    private fun publishPersistent(device: RelayDevice?) {
        val status = persistentStatus ?: return
        main.post { status(device) }
    }

    private fun networkChanged(context: Context) {
        RelayNative.networkChanged()
        worker.execute { warmDial.rearm() }
        if (wanted) updateLifetime(context)
    }

    private fun updateLifetime(context: Context, start: Boolean = true) {
        control.removeCallbacks(tick)
        val now = SystemClock.elapsedRealtime()
        val deadline = lifetime.deadline(now, owners.isNotEmpty(), persistentStatus != null)
        val eligibleUntil = deadline?.takeIf { selectedAccountRelay(context) != null }
        val wasWanted = wanted
        wanted = eligibleUntil != null
        if (eligibleUntil != null) {
            if (start) warm(context)
            control.postDelayed(tick, minOf(CLOUD_KEEPALIVE_MS, eligibleUntil - now))
        } else if (wasWanted) {
            worker.execute { if (!wanted) close() }
        }
    }

    /** Account preference changes invalidate in-flight admission as well as idle sessions. */
    fun routeChanged(context: Context, warm: Boolean = true) {
        if (!BuildConfig.DEBUG) return
        val app = context.applicationContext
        control.post { changeRoute(app, warm) }
    }

    private fun changeRoute(context: Context, warm: Boolean = true) {
        generation++
        publishPersistent(null)
        worker.execute {
            invalidate()
            warmDial.rearm()
        }
        updateLifetime(context, start = warm)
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
                if (wanted) control.post { updateLifetime(app) }
                return@execute
            }
            val existing = session.reuse(target)
            if (existing == 0L && !warmDial.shouldOpen()) {
                maintenanceQueued.set(false)
                return@execute
            }
            val started = SystemClock.elapsedRealtime()
            var path = "unknown"
            val result = runCatching {
                val handle = if (existing != 0L) existing else {
                    close()
                    RelayProbe.enterForeground(reportBusy = false)
                    try {
                        openTransport(app, device).also { session.install(target, it) }
                    } catch (error: Exception) {
                        RelayProbe.leaveForeground(reportBusy = false)
                        throw error
                    }
                }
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
            }.onFailure { close() }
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
                    updateLifetime(app)
                }
            }
            val outcome = result.exceptionOrNull()?.let { RelayFailure.of(it).kind } ?: "ok"
            MuniaLog.i("Cloud warm path=$path outcome=$outcome total_ms=${SystemClock.elapsedRealtime() - started}")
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
        if (!BuildConfig.DEBUG || !wanted || target.accountSession == null) return null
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
                // Passive model and status probes never validate via the Worker.
                // If no warm stream is ready, let the ordinary transport-only probe run.
                val handle = if (!explicit) {
                    session.reuse(target).takeIf { it != 0L } ?: throw RelayException("unreachable: no warm connection")
                } else connect(app, target, retry, ::remaining, ensureCurrent = {
                    if (cancelled.get() || !wanted || remaining() <= 0)
                        throw RelayException("timeout: probe ended")
                }, timing = Timing(), reconnecting = reconnecting)
                val reply = try {
                    sending = true
                    RelayNative.requestTimed(handle, if (capabilities) CAPABILITIES else LOCATORS,
                        remaining().coerceIn(1, ACCOUNT_GATE_BUDGET_MS))
                } catch (error: RelayException) {
                    if (RelayFailure.of(error) != RelayFailure.HOST_FAILED) throw error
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
        timing: Timing,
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
            lastRequest = SystemClock.elapsedRealtime()
            return opened
        } catch (error: Exception) {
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
