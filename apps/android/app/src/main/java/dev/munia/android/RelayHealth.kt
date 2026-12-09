package dev.munia.android

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject

internal enum class ServiceHealth { UNKNOWN, OK, DOWN }

internal data class HostHealth(
    val failure: RelayFailure? = null,
    val speech: ServiceHealth = ServiceHealth.UNKNOWN,
    val polish: ServiceHealth = ServiceHealth.UNKNOWN,
)

internal fun capabilitiesHealth(json: String): HostHealth {
    val reply = runCatching { JSONObject(json) }.getOrNull() ?: return HostHealth()
    val health = reply.optJSONObject("health")
    fun service(name: String) = when (health?.opt(name)) {
        "ok" -> ServiceHealth.OK
        "down" -> ServiceHealth.DOWN
        else -> ServiceHealth.UNKNOWN
    }
    return HostHealth(speech = service("speech"),
        polish = service("polish").takeUnless { reply.isNull("polish") } ?: ServiceHealth.UNKNOWN)
}

internal data class HealthTarget(val device: RelayDevice?, val accountSession: String? = null, val problem: String? = null)

internal data class HealthNotice(val title: String, val advice: String, val error: Boolean)

internal data class TapHealth(val notice: HealthNotice?, val checking: Boolean)

private const val HEALTHY_PERIOD = 30_000L
private const val BLOCKED_PERIOD = 5_000L
private const val POLISH_DOWN_PERIOD = 10_000L
internal const val RELAY_CHECK_ATTEMPT_MS = 2_800L

/** Main-thread scheduler. UI visibility and voice activity are shared across surfaces. */
internal class ConnectionChecks(
    private val now: () -> Long,
    private val later: (Long, () -> Unit) -> (() -> Unit),
    private val probe: (HealthTarget, Long, (HostHealth?) -> Unit) -> (() -> Unit),
    private val publish: (HealthTarget, HostHealth?) -> Unit,
) {
    private var target = HealthTarget(null)
    private var result: HostHealth? = null
    private var checkedAt = 0L
    private var visible = false
    private var busy = false
    private var tapRequested = false
    private var generation = 0
    private var cancelProbe: (() -> Unit)? = null
    private var cancelTimer: (() -> Unit)? = null

    fun notice() = healthNotice(target, result)

    fun update(newTarget: HealthTarget, networkChanged: Boolean = false) {
        if (newTarget != target || networkChanged) {
            tapRequested = false
            target = newTarget
            result = null
            stop()
            schedule()
        }
        publish(target, result)
    }

    fun setVisible(value: Boolean) {
        if (visible == value) return
        visible = value
        if (value) schedule() else if (!tapRequested) stop()
    }

    fun setBusy(value: Boolean) {
        if (busy == value) return
        busy = value
        if (value) {
            tapRequested = false
            stop()
        } else schedule()
    }

    fun report(origin: HealthTarget, update: (HostHealth) -> HostHealth) {
        if (origin != target || origin.device == null || target.problem != null) return
        tapRequested = false
        stop()
        accept(update(result ?: HostHealth()))
    }

    private fun stop() {
        generation++
        cancelProbe?.invoke()
        cancelProbe = null
        cancelTimer?.invoke()
        cancelTimer = null
    }

    fun refreshBlocked() {
        // A newly visible surface can share a check already in flight.
        if (!visible || busy || result?.blocksVoice() != true || cancelProbe != null) return
        cancelTimer?.invoke()
        cancelTimer = null
        schedule(immediately = true)
    }

    private fun HostHealth.blocksVoice() = failure != null || speech == ServiceHealth.DOWN

    /** A tap can refresh a stale result without making the overlay a polling surface. */
    fun requestOnTap(): Boolean {
        if (busy || target.device == null || target.problem != null) return false
        if (result != null && now() - checkedAt < period()) return false
        tapRequested = true
        if (cancelProbe == null) {
            cancelTimer?.invoke()
            cancelTimer = null
            schedule(immediately = true)
        }
        return true
    }

    private fun period() = when {
        result?.blocksVoice() == true -> BLOCKED_PERIOD
        result?.polish == ServiceHealth.DOWN -> POLISH_DOWN_PERIOD
        else -> HEALTHY_PERIOD
    }

    private fun schedule(immediately: Boolean = false) {
        if ((!visible && !tapRequested) || busy || target.device == null || target.problem != null) return
        if (cancelProbe != null || cancelTimer != null) return
        val delay = if (result == null || immediately) 0 else (checkedAt + period() - now()).coerceAtLeast(0)
        cancelTimer = later(delay) {
            cancelTimer = null
            attempt(retry = true)
        }
    }

    private fun attempt(retry: Boolean) {
        val id = ++generation
        cancelProbe = probe(target, RELAY_CHECK_ATTEMPT_MS) { health ->
            if (id == generation && (visible || tapRequested) && !busy) {
                cancelProbe = null
                when {
                    // An explicit check can pre-empt a capability probe without changing visibility.
                    health == null -> {
                        tapRequested = false
                        schedule(immediately = true)
                    }
                    health.failure != null && retry -> attempt(retry = false)
                    else -> accept(health)
                }
            }
        }
    }

    private fun accept(health: HostHealth) {
        tapRequested = false
        result = health
        checkedAt = now()
        publish(target, result)
        schedule()
    }
}

internal object RelayHealth {
    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<(HealthNotice?) -> Unit>()
    private val talkers = mutableSetOf<Any>()
    private var transportActive = false
    private var app: Context? = null
    private data class NetworkRoute(val default: Boolean, val internet: Boolean, val validated: Boolean, val links: LinkProperties?)
    private var networks = emptyMap<Network, NetworkRoute>()
    private val checks = ConnectionChecks(SystemClock::elapsedRealtime, { wait, action ->
        val task = Runnable(action)
        main.postDelayed(task, wait)
        val cancel: () -> Unit = { main.removeCallbacks(task) }
        cancel
    }, { target, budget, done -> RelayProbe.start(checkNotNull(app), target, budget, done) }, ::publish)

    private val preferences = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key in setOf("relay", "token", "expired", "selected-host", "selected-host-name", "use-account-host")) {
            main.post { app?.let { checks.update(target(it)) } }
        }
    }
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = changed()
        override fun onLost(network: Network) = changed()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = changed()
        override fun onLinkPropertiesChanged(network: Network, links: LinkProperties) = changed()

    }
    private val defaultNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = changed()
        override fun onLost(network: Network) = changed()
    }

    private fun changed() {
        main.post {
            val context = app ?: return@post
            val current = routes(context)
            val different = networks != current
            networks = current
            checks.update(target(context), networkChanged = different)
        }
    }

    fun observe(context: Context, listener: (HealthNotice?) -> Unit): () -> Unit {
        val current = context.applicationContext
        if (listeners.isEmpty()) {
            current.getSharedPreferences("speech_setup", Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener(preferences)
            accountPreferences(current).registerOnSharedPreferenceChangeListener(preferences)
            current.getSystemService(ConnectivityManager::class.java).apply {
                registerNetworkCallback(NetworkRequest.Builder().clearCapabilities().build(), networkCallback)
                registerDefaultNetworkCallback(defaultNetworkCallback)
            }
        }
        listeners.add(listener)
        refresh(current)
        checks.setVisible(true)
        checks.refreshBlocked()
        return {
            listeners.remove(listener)
            if (listeners.isEmpty()) {
                checks.setVisible(false)
                current.getSystemService(ConnectivityManager::class.java).apply {
                    unregisterNetworkCallback(networkCallback)
                    unregisterNetworkCallback(defaultNetworkCallback)
                }
                current.getSharedPreferences("speech_setup", Context.MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(preferences)
                accountPreferences(current).unregisterOnSharedPreferenceChangeListener(preferences)
            }
        }
    }

    fun checkOnTap(context: Context): TapHealth {
        refresh(context.applicationContext)
        return TapHealth(checks.notice(), checks.requestOnTap())
    }

    fun notice(context: Context): HealthNotice? {
        refresh(context.applicationContext)
        return checks.notice()
    }

    private fun refresh(context: Context) {
        app = context
        val latest = routes(context)
        val networkChanged = latest != networks
        networks = latest
        checks.update(target(context), networkChanged)
    }

    fun voiceActive(owner: Any, active: Boolean) {
        if (active) talkers.add(owner) else talkers.remove(owner)
        val busy = talkers.isNotEmpty()
        RelayProbe.recording(busy)
        // The floating mic service is itself a Context, unlike a VoicePanel.
        if (owner is Context) CloudInput.setActive(owner, owner, active)
        checks.setBusy(busy || transportActive)
    }

    fun transportActive(active: Boolean) {
        transportActive = active
        checks.setBusy(active || talkers.isNotEmpty())
    }

    fun origin(context: Context, device: RelayDevice): HealthTarget {
        val session = accountPreferences(context).getString("token", null).takeIf { device.locator.startsWith("https://") }
        return HealthTarget(device, session)
    }

    fun report(origin: HealthTarget, failure: RelayFailure?, service: ServiceHealthKind) {
        if (!current(origin)) return
        when (failure) {
            null -> checks.report(origin) { old ->
                when (service) {
                    ServiceHealthKind.SPEECH -> old.copy(failure = null, speech = ServiceHealth.OK)
                    ServiceHealthKind.POLISH -> old.copy(failure = null, polish = ServiceHealth.OK)
                }
            }
            RelayFailure.UNREACHABLE, RelayFailure.TIMEOUT, RelayFailure.NETWORK, RelayFailure.NOT_APPROVED,
            RelayFailure.INVALID_PAIRING, RelayFailure.ACCOUNT_OFFLINE, RelayFailure.ACCOUNT_SESSION,
            RelayFailure.ACCOUNT_ACCESS, RelayFailure.HOST_OFFLINE, RelayFailure.UNAVAILABLE ->
                checks.report(origin) { HostHealth(failure = failure) }
            else -> Unit
        }
    }

    fun admitted(origin: HealthTarget) {
        if (current(origin)) checks.report(origin) { it.copy(failure = null) }
    }

    private fun current(origin: HealthTarget): Boolean {
        val device = origin.device ?: return false
        val context = app ?: return true
        return SpeechSetup(context).relay == device && this.origin(context, device) == origin
    }

    @Suppress("DEPRECATION")
    private fun routes(context: Context): Map<Network, NetworkRoute> {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        // A Wi-Fi or Ethernet network need not have INTERNET or VALIDATED to reach a LAN host.
        val default = manager.activeNetwork
        return manager.allNetworks.mapNotNull { network ->
            manager.getNetworkCapabilities(network)?.let {
                network to NetworkRoute(network == default, it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED), manager.getLinkProperties(network))
            }
        }.toMap()
    }

    private fun target(context: Context): HealthTarget {
        val device = SpeechSetup(context).relay
        val account = accountPreferences(context)
        val problem = when {
            device == null && BuildConfig.DEBUG && account.getBoolean("expired", false) -> "Sign in again"
            device == null && BuildConfig.DEBUG && !account.contains("token") -> "Sign in or pair a device"
            device == null -> "Choose a service host"
            networks.isEmpty() -> "No network connection"
            else -> null
        }
        return (device?.let { origin(context, it) } ?: HealthTarget(null)).copy(problem = problem)
    }

    private fun publish(target: HealthTarget, health: HostHealth?) {
        val notice = healthNotice(target, health)
        listeners.toList().forEach { it(notice) }
    }
}

internal fun healthNotice(target: HealthTarget, health: HostHealth?): HealthNotice? {
    val device = target.device
    return when {
        target.problem != null -> HealthNotice(target.problem,
            if (device == null) "Open device settings to choose how to connect."
            else "Connect to Wi-Fi or another network and try again.", true)
        device == null -> null
        health?.failure != null -> HealthNotice("Can't connect to ${device.title}",
            when (health.failure) {
                RelayFailure.ACCOUNT_SESSION -> "Sign in again in Account."
                RelayFailure.ACCOUNT_OFFLINE -> "Try again when Koel Cloud is back."
                RelayFailure.NOT_APPROVED -> "Allow this device on the host, then try again."
                else -> "Make sure that device is on and hosting in Munia."
            }, true)
        health?.speech == ServiceHealth.DOWN -> HealthNotice("Speech isn't responding on ${device.title}",
            "Check Speech on that device, then try again.", true)
        health?.polish == ServiceHealth.DOWN -> HealthNotice("Polish isn't responding on ${device.title}",
            "Dictation will insert raw text. Translate may not work.", false)
        else -> null
    }
}

internal enum class ServiceHealthKind { SPEECH, POLISH }
