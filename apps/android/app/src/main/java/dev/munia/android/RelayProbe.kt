package dev.munia.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** Hosted Iroh traffic routes to the newest connection for an endpoint identity. */
internal object RelayProbe {
    private val worker = Executors.newSingleThreadExecutor()
    private val cancellationWorker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val transport = Any()
    private val state = Any()
    private var running: Attempt? = null
    private var foreground = 0
    private var busy = 0
    @Volatile private var recording = false
    private class VoiceInUse : Exception()

    fun recording(active: Boolean) {
        recording = active
        if (active) cancellationWorker.execute {
            synchronized(state) { if (recording) running?.cancelTransport() }
        }
    }

    private enum class Mode { CAPABILITIES, BACKGROUND_LOCATORS, EXPLICIT_LOCATORS }

    private class Attempt(val mode: Mode) {
        private val cancellation = CountDownLatch(1)
        val cancelled get() = cancellation.count == 0L
        var token = 0L
        fun markCancelled() = cancellation.countDown()

        // Only used by workers holding state, so the JNI token stays live.
        fun cancelTransport() {
            markCancelled()
            if (token != 0L) RelayNative.pairCancel(token)
        }

        fun waitForRetry(millis: Long) {
            if (cancellation.await(millis, TimeUnit.MILLISECONDS)) throw VoiceInUse()
        }
    }

    /** Speech only waits for cancelled native work to unwind, never for the account RPC or timeout. */
    fun enterForeground(reportBusy: Boolean = true) {
        synchronized(state) {
            foreground++
            if (reportBusy && ++busy == 1) main.post { RelayHealth.transportActive(true) }
            running?.cancelTransport()
        }
        synchronized(transport) { }
    }

    fun leaveForeground(reportBusy: Boolean = true) {
        synchronized(state) {
            foreground--
            if (reportBusy && --busy == 0) main.post { RelayHealth.transportActive(false) }
        }
    }

    fun start(context: Context, target: HealthTarget, budget: Long, connect: Boolean, done: (HostHealth?) -> Unit): () -> Unit {
        var settled = false
        val stop = run(context, target, Mode.CAPABILITIES, budget, connect = connect) { result ->
            if (!settled) {
                settled = true
                done(result.fold({ capabilitiesHealth(it.optString("reply")) },
                    { if (it is VoiceInUse) null else HostHealth(failure = RelayFailure.of(it)) }))
            }
        }
        val timeout = Runnable {
            if (!settled) {
                settled = true
                stop()
                done(HostHealth(failure = RelayFailure.TIMEOUT))
            }
        }
        main.postDelayed(timeout, budget)
        return {
            main.removeCallbacks(timeout)
            if (!settled) {
                settled = true
                stop()
            }
        }
    }

    fun check(context: Context, device: RelayDevice, retry: Boolean, done: (RelayEvent) -> Unit) {
        main.post { done(RelayEvent.Connecting) }
        val app = context.applicationContext
        RelayHealth.onMetadata {
            val target = RelayHealth.origin(app, device)
            run(app, target, Mode.EXPLICIT_LOCATORS, retry = retry,
                reconnecting = { main.post { done(RelayEvent.Reconnecting) } }) { result ->
                publishConnection(app, device, result, done, publishPresence = true)
            }
        }
    }

    fun checkBackground(context: Context, device: RelayDevice, done: (RelayEvent) -> Unit) {
        val app = context.applicationContext
        RelayHealth.onMetadata {
            val target = RelayHealth.origin(app, device)
            fun attempt(retry: Boolean) {
                run(app, target, Mode.BACKGROUND_LOCATORS, RELAY_CHECK_ATTEMPT_MS) { result ->
                    if (retry && result.isFailure && result.exceptionOrNull() !is VoiceInUse) attempt(false)
                    else publishConnection(app, device, result, done)
                }
            }
            attempt(true)
        }
    }

    private fun publishConnection(app: Context, device: RelayDevice, result: Result<JSONObject>,
        done: (RelayEvent) -> Unit, publishPresence: Boolean = false) {
        RelayHealth.onMetadata {
            val event = connectionEvent(app, device, result, publishPresence)
            main.post { done(event) }
        }
    }

    private fun connectionEvent(app: Context, device: RelayDevice, result: Result<JSONObject>,
        publishPresence: Boolean = false): RelayEvent =
        result.fold({ response ->
            val path = response.optString("path")
            val found = runCatching { RelayDevice.parse(response.optString("reply")) }.getOrNull()
                ?.takeIf { it.hostEndpointId == device.hostEndpointId }?.copy(hostName = device.hostName)
            val cloud = device.locator.startsWith("https://")
            if (cloud && SpeechSetup(app).relay == device) found?.let { rememberAccountLocators(app, it) }
            if (BuildConfig.CLOUD_INTEGRATION && publishPresence) AccountPresence.observed(app, path)
            RelayEvent.Connected(path, found.takeUnless { cloud })
        }, { error ->
            if (error is VoiceInUse) RelayEvent.CheckCancelled else RelayEvent.Failed(RelayFailure.of(error))
        })

    private fun run(
        context: Context,
        target: HealthTarget,
        mode: Mode,
        budget: Long? = null,
        retry: Boolean = false,
        connect: Boolean = false,
        reconnecting: () -> Unit = {},
        done: (Result<JSONObject>) -> Unit,
    ): () -> Unit {
        val app = context.applicationContext
        if (target.device?.locator?.startsWith("https://") == true) {
            // A passive check only asks an open connection. Retry and network changes may dial a new one.
            CloudInput.probe(app, target, mode == Mode.CAPABILITIES, mode == Mode.EXPLICIT_LOCATORS || connect,
                budget, retry, reconnecting, done)?.let { return it }
            if (mode == Mode.CAPABILITIES) {
                main.post { done(Result.failure(RelayException("unreachable: no active cloud connection"))) }
                return {}
            }
        }
        val attempt = Attempt(mode)
        if (mode == Mode.EXPLICIT_LOCATORS) cancellationWorker.execute {
            synchronized(state) { running?.takeIf { it.mode != Mode.EXPLICIT_LOCATORS }?.cancelTransport() }
        }
        worker.execute {
            val started = SystemClock.elapsedRealtime()
            fun ensureIdle() {
                if (attempt.cancelled || foreground > 0 || recording) throw VoiceInUse()
            }
            fun remaining(deadline: Long) = (deadline - SystemClock.elapsedRealtime()).takeIf { it > 0 }
                ?: throw RelayException("timeout: probe admission deadline exceeded")
            fun validate(device: RelayDevice, millis: Long) {
                synchronized(state) { ensureIdle() }
                requireCurrentAccountSelection(app, device.hostEndpointId, millis)
            }
            val result = runCatching {
                val device = checkNotNull(target.device)
                if (!RelayNative.available) throw RelayException("unavailable: no Relay bridge")
                synchronized(state) {
                    ensureIdle()
                    running = attempt
                }
                val cloud = BuildConfig.CLOUD_INTEGRATION && device.locator.startsWith("https://")
                val explicit = mode == Mode.EXPLICIT_LOCATORS
                fun open(deadline: Long?): JSONObject {
                    synchronized(state) { ensureIdle() }
                    if (RelayHealth.origin(app, device) != target || SpeechSetup(app).relay != device)
                        throw RelayException("invalid-pairing: probe target changed")
                    val seed = if (cloud) PhoneIdentity.accountSeed(app) else PhoneIdentity.seed(app)
                    val locator = if (cloud) device.locator else device.nativeLocators
                    val ca = if (cloud) bundledRelayCa(app) else null
                    val direct = if (cloud) accountDirectLocators(app, device.hostEndpointId) else null
                    return synchronized(transport) {
                        synchronized(state) {
                            ensureIdle()
                            attempt.token = RelayNative.pairToken()
                        }
                        try {
                            JSONObject(RelayNative.probe(attempt.token, seed, device.hostEndpointId, locator,
                                ca, direct, deadline?.let(::remaining) ?: 0, mode != Mode.CAPABILITIES, explicit))
                        } finally {
                            synchronized(state) {
                                RelayNative.pairDropToken(attempt.token)
                                attempt.token = 0
                            }
                        }
                    }
                }
                if (explicit && cloud) {
                    openAccountHost(retry, reconnecting, ::open, wait = attempt::waitForRetry,
                        validateSelection = { validate(device, it) })
                } else {
                    open(budget?.let { started + it })
                }
            }
            synchronized(state) { if (running === attempt) running = null }
            main.post {
                done(if (attempt.cancelled) Result.failure(VoiceInUse()) else result)
            }
        }
        return {
            attempt.markCancelled()
            cancellationWorker.execute { synchronized(state) { attempt.cancelTransport() } }
        }
    }
}
