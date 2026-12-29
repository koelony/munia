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
import java.util.concurrent.Executors
import org.json.JSONObject

internal enum class ServiceHealth { UNKNOWN, OK, DOWN }

internal data class HostHealth(
    val failure: RelayFailure? = null,
    val speech: ServiceHealth = ServiceHealth.UNKNOWN,
    val polish: ServiceHealth = ServiceHealth.UNKNOWN,
    val dictionary: Boolean? = null,
    val pronunciations: Boolean = false,
    /** The host runs Qwen3-ASR and takes words with the audio. */
    val speechDictionary: Boolean = false,
)

internal fun capabilitiesHealth(json: String): HostHealth {
    val reply = runCatching { JSONObject(json) }.getOrNull() ?: return HostHealth(dictionary = false)
    val health = reply.optJSONObject("health")
    fun service(name: String) = when (health?.opt(name)) {
        "ok" -> ServiceHealth.OK
        "down" -> ServiceHealth.DOWN
        else -> ServiceHealth.UNKNOWN
    }
    return HostHealth(speech = service("speech"), dictionary = reply.opt("dictionary") == true,
        pronunciations = reply.opt("pronunciations") == true, speechDictionary = reply.opt("speech_dictionary") == true,
        polish = service("polish").takeUnless { reply.isNull("polish") } ?: ServiceHealth.UNKNOWN)
}

internal data class HealthTarget(val device: RelayDevice?, val accountSession: String? = null, val problem: Int? = null)

internal data class HealthNotice(
    val title: String,
    val advice: String,
    val error: Boolean,
    val retry: Boolean = false,
    val needsSetup: Boolean = error && !retry,
    val checking: Boolean = false,
)

private const val HEALTHY_PERIOD = 30_000L
private const val BLOCKED_PERIOD = 5_000L
private const val POLISH_DOWN_PERIOD = 10_000L
internal const val RELAY_CHECK_ATTEMPT_MS = 2_800L
/** A check that may open a connection: Koel Cloud admission plus a relay or direct dial. */
internal const val RELAY_CONNECT_ATTEMPT_MS = 10_000L

/** Main-thread scheduler. UI visibility and voice activity are shared across surfaces. */
internal class ConnectionChecks(
    private val now: () -> Long,
    private val later: (Long, () -> Unit) -> (() -> Unit),
    /** `connect` asks for a check that opens a connection when none is open; otherwise it only uses an open one. */
    private val probe: (HealthTarget, Long, Boolean, (HostHealth?) -> Unit) -> (() -> Unit),
    private val nextOfflineCheck: (HealthTarget) -> Long? = { null },
    private val publish: (HealthTarget, HostHealth?) -> Unit,
) {
    private var target = HealthTarget(null)
    private var result: HostHealth? = null
    private var checkedAt = 0L
    private var visible = false
    private var busy = false
    private var retryRequested = false
    // Set by Retry or a network change: the next check may dial instead of reusing an open connection.
    private var connectRequested = false
    private var generation = 0
    private var cancelProbe: (() -> Unit)? = null
    private var cancelTimer: (() -> Unit)? = null

    /** What the host last said about itself. */
    fun support(origin: HealthTarget): HostHealth? =
        if (origin == target && target.device != null && target.problem == null) result else null

    fun dictionarySupport(origin: HealthTarget): Boolean? = support(origin)?.dictionary

    fun notice(context: Context) = healthNotice(context, target, result, nextOfflineCheck(target), now())

    fun retry() {
        if (busy || target.device == null || target.problem != null) return
        if (retryRequested && (cancelProbe != null || cancelTimer != null)) return
        stop()
        result = null
        retryRequested = true
        connectRequested = true
        publish(target, result)
        schedule()
    }

    fun update(newTarget: HealthTarget, networkChanged: Boolean = false) {
        val checkNetwork = networkChanged && newTarget.accountSession == null
        if (newTarget != target || checkNetwork) {
            retryRequested = false
            connectRequested = checkNetwork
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
        if (value) schedule() else if (!retryRequested) stop()
    }

    fun setBusy(value: Boolean) {
        if (busy == value) return
        busy = value
        if (value) {
            retryRequested = false
            stop()
        } else schedule()
    }

    fun report(origin: HealthTarget, update: (HostHealth) -> HostHealth) {
        if (origin != target || origin.device == null || target.problem != null) return
        retryRequested = false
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

    private fun period() = when {
        result?.blocksVoice() == true -> BLOCKED_PERIOD
        result?.polish == ServiceHealth.DOWN -> POLISH_DOWN_PERIOD
        else -> HEALTHY_PERIOD
    }

    private fun schedule(immediately: Boolean = false) {
        if ((!visible && !retryRequested) || busy || target.device == null ||
            target.device?.isHosted == true || target.problem != null) return
        if (cancelProbe != null || cancelTimer != null) return
        val delay = if (result == null || immediately) 0 else (checkedAt + period() - now()).coerceAtLeast(0)
        cancelTimer = later(delay) {
            cancelTimer = null
            attempt(retry = true)
        }
    }

    private fun attempt(retry: Boolean) {
        val id = ++generation
        val connect = connectRequested
        cancelProbe = probe(target, if (connect) RELAY_CONNECT_ATTEMPT_MS else RELAY_CHECK_ATTEMPT_MS, connect) { health ->
            if (id == generation && (visible || retryRequested) && !busy) {
                cancelProbe = null
                when {
                    // An explicit check can pre-empt a capability probe without changing visibility.
                    health == null -> {
                        retryRequested = false
                        schedule(immediately = true)
                    }
                    health.failure != null && retry -> attempt(retry = false)
                    else -> accept(health)
                }
            }
        }
    }

    private fun accept(health: HostHealth) {
        retryRequested = false
        connectRequested = false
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
    private var loggedState = ""
    private var app: Context? = null
    private val metadata = Executors.newSingleThreadExecutor()
    @Volatile private var selection: HealthTarget? = null
    private var revision = 0
    private var refreshQueued = false
    private data class NetworkRoute(val default: Boolean, val internet: Boolean, val validated: Boolean, val links: LinkProperties?)
    private var networks = emptyMap<Network, NetworkRoute>()
    private val checks = ConnectionChecks(SystemClock::elapsedRealtime, { wait, action ->
        val task = Runnable(action)
        main.postDelayed(task, wait)
        val cancel: () -> Unit = { main.removeCallbacks(task) }
        cancel
    }, { target, budget, connect, done -> RelayProbe.start(checkNotNull(app), target, budget, connect, done) }, CloudInput::nextOfflineCheck, ::publish)

    private val preferences = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key in setOf("relay", "token", "expired", "require-host-choice", "selected-host", "selected-host-name", "use-account-host")) {
            selection = null
            revision++
            refresh()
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
        main.post { if (listeners.isNotEmpty()) refresh() }
    }

    private fun initialize(context: Context) {
        if (app != null) return
        val current = context.applicationContext
        app = current
        CloudInput.start(current)
        metadata.execute {
            current.getSharedPreferences("speech_setup", Context.MODE_PRIVATE)
                .registerOnSharedPreferenceChangeListener(preferences)
            accountPreferences(current).registerOnSharedPreferenceChangeListener(preferences)
            current.getSystemService(ConnectivityManager::class.java).apply {
                registerNetworkCallback(NetworkRequest.Builder().clearCapabilities().build(), networkCallback)
                registerDefaultNetworkCallback(defaultNetworkCallback)
            }
        }
    }

    fun observe(context: Context, listener: (HealthNotice?) -> Unit): () -> Unit {
        initialize(context)
        listeners.add(listener)
        listener(checks.notice(context).takeIf { selection != null })
        checks.setVisible(true)
        checks.refreshBlocked()
        refresh()
        return {
            listeners.remove(listener)
            if (listeners.isEmpty()) checks.setVisible(false)
        }
    }

    fun retry(context: Context) {
        initialize(context)
        // Retry counts as use, so an idle Koel Cloud session is wanted again before the check dials it.
        CloudInput.retry(context) {
            checks.retry()
            refresh()
        }
    }

    /** Resolves the recording target without gating capture on a network probe. */
    fun withSelection(context: Context, done: (HealthTarget) -> Unit) {
        initialize(context)
        loadSelection(done)
    }

    fun dictionarySupport(origin: HealthTarget? = selection): Boolean? =
        origin?.let(::hostSupport)?.dictionary

    fun hostSupport(origin: HealthTarget): HostHealth? = origin.takeIf { isSelected(it) }?.let(checks::support)

    fun isSelected(origin: HealthTarget): Boolean =
        selection?.let { it.device == origin.device && it.accountSession == origin.accountSession } == true

    fun onMetadata(action: () -> Unit) = metadata.execute(action)

    private fun refresh() {
        if (refreshQueued || app == null) return
        refreshQueued = true
        loadSelection { refreshQueued = false }
    }

    private fun loadSelection(done: (HealthTarget) -> Unit) {
        val context = checkNotNull(app)
        val epoch = revision
        metadata.execute {
            val latest = routes(context)
            val current = target(context, latest.isEmpty())
            main.post {
                if (epoch != revision) {
                    loadSelection(done)
                    return@post
                }
                val different = latest != networks
                networks = latest
                selection = current
                checks.update(current, networkChanged = different)
                done(current)
            }
        }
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
        val session = accountPreferences(context).getString("token", null).takeIf { device.isHosted || device.locator.startsWith("https://") }
        return HealthTarget(device, session)
    }

    fun report(origin: HealthTarget, failure: RelayFailure?, service: ServiceHealthKind) {
        if (!isSelected(origin)) return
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
        if (isSelected(origin)) checks.report(origin) { it.copy(failure = null) }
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

    private fun target(context: Context, noNetwork: Boolean): HealthTarget {
        val setup = SpeechSetup(context)
        val device = setup.relay
        val account = accountPreferences(context)
        val problem = when {
            device == null && BuildConfig.CLOUD_INTEGRATION && setup.requireHostChoice ->
                R.string.voice_choose_host
            device == null && BuildConfig.CLOUD_INTEGRATION && account.getBoolean("expired", false) -> R.string.sign_in_again
            device == null && BuildConfig.CLOUD_INTEGRATION && !account.contains("token") -> R.string.health_login
            device == null -> R.string.health_choose
            noNetwork -> R.string.health_offline
            else -> null
        }
        return (device?.let { origin(context, it) } ?: HealthTarget(null)).copy(problem = problem)
    }

    private fun publish(target: HealthTarget, health: HostHealth?) {
        val state = when {
            target.device == null -> "no_host"
            target.problem != null || health?.failure != null -> "offline"
            target.device?.isHosted == true -> "ready"
            health == null -> "connecting"
            health.speech == ServiceHealth.DOWN -> "speech_down"
            health.polish == ServiceHealth.DOWN -> "polish_down"
            else -> "ready"
        }
        if (loggedState != state) {
            loggedState = state
            MuniaLog.i("Voice connection state=$state")
        }
        val notice = healthNotice(checkNotNull(app), target, health, CloudInput.nextOfflineCheck(target), SystemClock.elapsedRealtime())
        listeners.toList().forEach { it(notice) }
    }
}

internal fun healthNotice(
    context: Context,
    target: HealthTarget,
    health: HostHealth?,
    nextCheck: Long? = null,
    now: Long = 0,
): HealthNotice? {
    val device = target.device
    return when {
        device == null -> target.problem?.let { HealthNotice(context.getString(it), context.getString(R.string.health_setup), true) }
        target.problem != null -> HealthNotice(context.getString(R.string.health_unreachable, device.title),
            context.getString(R.string.health_connect), error = false, retry = true)
        device.isHosted -> null
        nextCheck != null -> {
            val minutes = ((nextCheck - now).coerceAtLeast(1) + 59_999) / 60_000
            HealthNotice(context.getString(R.string.health_host_offline), context.getString(R.string.health_next_check, minutes), error = false, retry = true)
        }
        health == null -> HealthNotice(context.getString(R.string.pairing_connecting, device.title), "", false, checking = true)
        health.failure != null -> HealthNotice(context.getString(R.string.health_unreachable, device.title),
            when (health.failure) {
                RelayFailure.ACCOUNT_SESSION -> context.getString(R.string.health_login_help)
                RelayFailure.ACCOUNT_OFFLINE -> context.getString(R.string.health_cloud_retry)
                RelayFailure.NOT_APPROVED -> context.getString(R.string.health_approve)
                else -> context.getString(R.string.health_host_help)
            }, error = false, retry = true)
        health.speech == ServiceHealth.DOWN -> HealthNotice(context.getString(R.string.health_speech, device.title),
            context.getString(R.string.health_speech_help), error = false, retry = true)
        health.polish == ServiceHealth.DOWN -> HealthNotice(context.getString(R.string.health_polish, device.title),
            context.getString(R.string.health_polish_help), false)
        else -> null
    }
}

internal enum class ServiceHealthKind { SPEECH, POLISH }
