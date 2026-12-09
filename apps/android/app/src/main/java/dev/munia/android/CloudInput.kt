package dev.munia.android

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal const val ACCOUNT_GATE_BUDGET_MS = 5_000L
internal const val CLOUD_GATE_TTL_MS = 30 * 60 * 1_000L
// KoelRelay closes an inactive request stream after 120 seconds.
internal const val CLOUD_SESSION_IDLE_MS = 110_000L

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

/** All cloud requests, warm-up, and native handle disposal run on the same worker. */
internal object CloudInput {
    private val main = Handler(Looper.getMainLooper())
    val worker = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private val gate = CloudGate(SystemClock::elapsedRealtime)
    private val session = CloudSession(RelayNative::isOpen, RelayNative::close)
    private val owners = mutableSetOf<Any>() // Main thread only.
    @Volatile private var inputActive = false
    @Volatile private var generation = 0L
    private var idleClose: ScheduledFuture<*>? = null
    private var observedPreferences: SharedPreferences? = null
    private var observedContext: Context? = null
    private val routePreferences = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key in setOf("token", "expired", "selected-host", "use-account-host")) {
            observedContext?.let { routeChanged(it) }
        }
    }

    @Synchronized
    fun observeAccount(context: Context) {
        if (!BuildConfig.DEBUG || observedPreferences != null) return
        val app = context.applicationContext
        observedContext = app
        observedPreferences = accountPreferences(app).also {
            it.registerOnSharedPreferenceChangeListener(routePreferences)
        }
    }

    class Timing {
        var reused = false
        var accountCached: Boolean? = null
        var accountMillis = 0L
        var connectMillis = 0L
    }

    fun setActive(context: Context, owner: Any, active: Boolean) {
        if (!BuildConfig.DEBUG || !RelayNative.available) return
        observeAccount(context)
        val changed = if (active) owners.add(owner) else owners.remove(owner)
        if (!changed) return
        inputActive = owners.isNotEmpty()
        if (active) warm(context)
        else if (!inputActive) worker.execute { if (!inputActive) close() }
    }

    /** Network and account preference changes invalidate in-flight admission as well as idle sessions. */
    fun routeChanged(context: Context, warm: Boolean = true) {
        if (!BuildConfig.DEBUG) return
        generation++
        worker.execute { invalidate() }
        if (warm && inputActive) warm(context)
    }

    private fun warm(context: Context) {
        val app = context.applicationContext
        val device = selectedAccountRelay(app) ?: return
        val target = RelayHealth.origin(app, device)
        val epoch = generation
        worker.execute {
            if (!inputActive || epoch != generation) return@execute
            val started = SystemClock.elapsedRealtime()
            val timing = Timing()
            var path = "unknown"
            val result = runCatching {
                val handle = connect(app, target, retry = false, remaining = { ACCOUNT_GATE_BUDGET_MS },
                    timing = timing, ensureCurrent = {
                        if (!inputActive || epoch != generation)
                            throw RelayException("invalid-pairing: input closed")
                    })
                path = RelayNative.path(handle)
                AccountPresence.observed(app, path)
                main.post { RelayHealth.admitted(target) }
            }.onFailure { invalidate() }
            val outcome = result.exceptionOrNull()?.let { RelayFailure.of(it).kind } ?: "ok"
            MuniaLog.i("Cloud warm path=$path outcome=$outcome reused=${timing.reused} " +
                "account_cached=${timing.accountCached ?: "n/a"} account_ms=${timing.accountMillis} " +
                "connect_ms=${timing.connectMillis} total_ms=${SystemClock.elapsedRealtime() - started}")
        }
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
                    requireAvailableAccountHost(app, device.hostEndpointId, rpcBudget())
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
        if (existing == 0L && close()) gate.invalidate()
        if (existing != 0L) {
            checkAccount(remaining())
            current()
            if (session.reuse(target) != 0L) {
                scheduleIdleClose()
                timing.reused = true
                return existing
            }
            close()
            gate.invalidate()
        }
        RelayProbe.enterForeground()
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
                    openPreferred(app, device)
                } catch (error: Exception) {
                    gate.invalidate()
                    throw error
                } finally {
                    timing.connectMillis += SystemClock.elapsedRealtime() - started
                }
            }, validateSelection = {
                gate.invalidate()
                checkAccount(it)
            })
            current()
            session.install(target, opened)
            scheduleIdleClose()
            return opened
        } catch (error: Exception) {
            try {
                if (opened != 0L) RelayNative.close(opened)
            } finally {
                RelayProbe.leaveForeground()
            }
            throw error
        }
    }

    private fun openPreferred(app: Context, device: RelayDevice): Long {
        val host = device.hostEndpointId
        val seed = PhoneIdentity.accountSeed(app)
        val ca = bundledRelayCa(app)
        val known = accountDirectLocators(app, host)
        val handle = RelayNative.openCloud(seed, host, device.locator, ca, known)
        val initialPath = RelayNative.path(handle)
        val relayed = initialPath == "relay"
        MuniaLog.i("Cloud admission known_direct=${known != null} initial_path=$initialPath")

        // The authenticated lookup also warms host authorization. On the relay, it can bootstrap
        // direct admission before the first payload. No account service stores the locators.
        val reply = try {
            RelayNative.requestTimed(handle, """{"v":1,"kind":"locators"}""".encodeToByteArray(), ACCOUNT_GATE_BUDGET_MS)
        } catch (error: RelayException) {
            // A legacy host may reject this optional request without breaking the stream.
            val failure = RelayFailure.of(error)
            MuniaLog.i("Cloud locator lookup outcome=${failure.kind}")
            if (failure == RelayFailure.HOST_FAILED) return handle
            RelayNative.close(handle)
            return RelayNative.openCloud(seed, host, device.locator, ca, known)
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
        if (!relayed || !updated) return handle
        val direct = runCatching { RelayNative.openCloudDirect(seed, host, found.nativeLocators) }
            .onFailure { MuniaLog.i("Cloud direct upgrade outcome=${RelayFailure.of(it).kind}") }
            .getOrNull() ?: return handle
        RelayNative.close(handle)
        return direct
    }

    fun finished(app: Context, failure: RelayFailure?) {
        if (failure != null) {
            invalidate()
            if (failure.hostMayReturn) main.post { if (inputActive) warm(app) }
        } else if (inputActive) {
            scheduleIdleClose()
        } else {
            close()
        }
    }

    private fun scheduleIdleClose() {
        idleClose?.cancel(false)
        idleClose = worker.schedule({ close() }, CLOUD_SESSION_IDLE_MS, TimeUnit.MILLISECONDS)
    }

    private fun invalidate() {
        gate.invalidate()
        close()
    }

    private fun close(): Boolean {
        idleClose?.cancel(false)
        idleClose = null
        if (!session.clear()) return false
        RelayProbe.leaveForeground()
        return true
    }
}
