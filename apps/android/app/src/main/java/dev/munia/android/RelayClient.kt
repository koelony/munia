package dev.munia.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The longest WAV the Munia Relay Host accepts in one request. Chunks stay at 28 s or less. */
internal const val RELAY_HOST_MAX_SECONDS = 30

/** The Host's per-request WAV cap, header included: 30 s of 16 kHz mono PCM16. */
internal const val RELAY_HOST_MAX_WAV_BYTES = 960_044

/**
 * What the bridge speaks, logged once per dictation session and connection test so field logs
 * show the transport: koel-relay 2ac02de's wire v1 over QUIC with UDP GSO off.
 */
internal const val RELAY_TRANSPORT_NOTE = "koel-connect/1 (koel-relay 2ac02de wire v1), QUIC, gso=off"

/** KoelRelay frames carry at most 1 MiB (`MAX_PAYLOAD_BYTES`). */
internal const val RELAY_MAX_REQUEST_BYTES = 1024 * 1024

internal sealed interface RelayEvent {
    data object Connecting : RelayEvent
    data object Reconnecting : RelayEvent
    data object Sending : RelayEvent
    data object NoSpeech : RelayEvent
    data object CheckCancelled : RelayEvent
    data class Connected(val path: String, val updated: RelayDevice? = null) : RelayEvent
    data class Transcript(val text: String, val path: String) : RelayEvent
    data class Failed(val failure: RelayFailure) : RelayEvent
}

/** Why a chunk cannot go to the Host as one request, or null when it fits. */
internal fun relayRejection(milliseconds: Int, bytes: Long): RelayFailure? =
    if (milliseconds > RELAY_HOST_MAX_SECONDS * 1000 || bytes > RELAY_HOST_MAX_WAV_BYTES ||
        bytes > RELAY_MAX_REQUEST_BYTES) RelayFailure.TOO_LARGE else null

/**
 * Serializes speech jobs and reports [RelayEvent]s on the main thread. Polish has a separate
 * worker so a completed section can be polished while the next section is being recorded.
 * Cloud jobs share the selected host's ordered stream. Direct QR pairing uses per-job sessions.
 */
internal object RelayClient {
    private val worker = Executors.newSingleThreadExecutor()
    private val polishWorker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    /** Authenticates the Host and waits for admission without sending audio. */
    fun check(context: Context, device: RelayDevice, retry: Boolean = true, onEvent: (RelayEvent) -> Unit) {
        MuniaLog.i("Relay transport: $RELAY_TRANSPORT_NOTE")
        RelayProbe.check(context, device, retry, onEvent)
    }

    fun checkBackground(context: Context, device: RelayDevice, onEvent: (RelayEvent) -> Unit) {
        RelayProbe.checkBackground(context, device, onEvent)
    }

    /**
     * Sends [wave] as one request. Jobs run one at a time in submission order, so chunks reach the
     * Mac in recording order. The file is deleted once read unless [keepFile] is set, in which case
     * the caller deletes it (for example after a retry); a file deleted before its turn fails the
     * job without sending anything.
     */
    fun transcribe(context: Context, device: RelayDevice, wave: File, keepFile: Boolean = false,
        route: DictationRoute? = null, onEvent: (RelayEvent) -> Unit) =
        run(context, device, wave, keepFile, route = route, onEvent = onEvent)

    fun translate(context: Context, device: RelayDevice, text: String, target: TranslationLanguage,
        onEvent: (RelayEvent) -> Unit) {
        val bytes = translationPayload(text, target)
        if (bytes.size > RELAY_MAX_REQUEST_BYTES) return post(onEvent, RelayEvent.Failed(RelayFailure.TOO_LARGE))
        run(context, device, null, payload = bytes, onEvent = onEvent)
    }

    fun polish(context: Context, device: RelayDevice, payload: ByteArray, attempt: PolishAttempt,
        onEvent: (RelayEvent) -> Unit) =
        run(context, device, null, payload = payload, retry = false, polish = attempt, onEvent = onEvent)

    private fun run(context: Context, device: RelayDevice, wave: File?, keepFile: Boolean = false, payload: ByteArray? = null, retry: Boolean = true,
        polish: PolishAttempt? = null, route: DictationRoute? = null, onEvent: (RelayEvent) -> Unit) {
        val app = context.applicationContext
        val origin = RelayHealth.origin(app, device)
        val cloud = BuildConfig.DEBUG && device.locator.startsWith("https://")
        val executor = when {
            cloud -> CloudInput.worker
            polish != null -> polishWorker
            else -> worker
        }
        val submitted = SystemClock.elapsedRealtime()
        executor.execute {
            val dequeued = SystemClock.elapsedRealtime()
            val bytes = try {
                payload ?: wave?.readBytes()
            } catch (_: Exception) {
                null
            } finally {
                if (!keepFile) wave?.delete()
            }
            if (bytes == null) return@execute post(onEvent, RelayEvent.Failed(RelayFailure.OTHER))
            val voice = if (wave != null) {
                val rejection = relayRejection(0, bytes.size.toLong())
                if (rejection != null) return@execute post(onEvent, RelayEvent.Failed(rejection))
                val activity = RelayVoice.measure(bytes)
                    ?: return@execute post(onEvent, RelayEvent.Failed(RelayFailure.BAD_RESPONSE))
                val decision = if (activity.hasSpeech) "speech" else "no_speech"
                MuniaLog.i("Relay voice check: duration_ms=${activity.durationMs} peak_dbfs=${activity.peakDb.toInt()} " +
                    "noise_dbfs=${activity.noiseFloorDb.toInt()} voiced_ms=${activity.voicedMs} decision=$decision")
                if (!activity.hasSpeech) return@execute post(onEvent, RelayEvent.NoSpeech)
                activity
            } else null
            if (!RelayNative.available) return@execute post(onEvent, RelayEvent.Failed(RelayFailure.UNAVAILABLE))
            if (!cloud) RelayProbe.enterForeground()
            try {
                val job = when {
                    polish != null -> "polish"
                    payload != null -> "translate"
                    else -> "speech"
                }
                val started = SystemClock.elapsedRealtime()
                var path = "unknown"
                val timing = CloudInput.Timing()
                var requestMillis = 0L
                var uploadMillis = -1L
                var suppressedEcho = false
                post(onEvent, RelayEvent.Connecting)
                var handle = 0L
                fun ensureCurrentRoute() {
                    if (route?.isCurrent() == false) throw RelayException("invalid-pairing: dictation route changed")
                    polish?.remainingMillis()
                }
                val event = try {
                    ensureCurrentRoute()
                    handle = if (cloud) {
                        CloudInput.connect(app, origin, retry,
                            remaining = { polish?.remainingMillis() ?: ACCOUNT_GATE_BUDGET_MS },
                            ensureCurrent = ::ensureCurrentRoute, timing = timing,
                            reconnecting = { post(onEvent, RelayEvent.Reconnecting) })
                    } else {
                        val connecting = SystemClock.elapsedRealtime()
                        RelayNative.open(PhoneIdentity.seed(app), device.hostEndpointId, device.nativeLocators).also {
                            timing.connectMillis = SystemClock.elapsedRealtime() - connecting
                        }
                    }
                    ensureCurrentRoute()
                    path = RelayNative.path(handle)
                    if (BuildConfig.DEBUG) AccountPresence.observed(app, path)
                    fun accountStillSelected() = RelayHealth.origin(app, device) == origin && SpeechSetup(app).relay == device
                    if (cloud && (!accountStillSelected() || (keepFile && wave?.exists() == false))) {
                        throw RelayException("invalid-pairing: job or host changed")
                    }
                    val requestTimeout = polish?.beginRequest()
                    post(onEvent, RelayEvent.Sending)
                    val sending = SystemClock.elapsedRealtime()
                    val reply = try {
                        if (requestTimeout == null) RelayNative.request(handle, bytes)
                        else RelayNative.requestTimed(handle, bytes, requestTimeout)
                    } finally {
                        requestMillis = SystemClock.elapsedRealtime() - sending
                        uploadMillis = RelayNative.uploadMillis(handle)
                    }
                    if (cloud && !accountStillSelected())
                        throw RelayException("invalid-pairing: job or host changed")
                    suppressedEcho = voice?.suppressesCantoneseEcho(reply) == true
                    RelayEvent.Transcript(if (suppressedEcho) "" else reply, path)
                } catch (error: Exception) {
                    MuniaLog.i("Relay error: ${error.javaClass.simpleName} kind=${(error as? RelayException)?.kind ?: "-"}")
                    val failure = RelayFailure.of(error)
                    RelayEvent.Failed(if (payload != null && polish == null && failure == RelayFailure.HOST_FAILED)
                        RelayFailure.TRANSLATION_FAILED else failure)
                } finally {
                    if (!cloud && handle != 0L) RelayNative.close(handle)
                }
                val failure = (event as? RelayEvent.Failed)?.failure
                if (cloud) CloudInput.finished(app, failure)
                val outcome = when {
                    failure != null -> failure.kind
                    suppressedEcho -> "hallucination_guard"
                    voice != null && (event as? RelayEvent.Transcript)?.text.isNullOrBlank() -> "host_no_speech"
                    else -> "ok"
                }
                MuniaLog.i("Relay $job path=$path outcome=$outcome reused=${timing.reused} connect_ms=${timing.connectMillis} " +
                    "account_cached=${timing.accountCached ?: "n/a"} account_ms=${timing.accountMillis} " +
                    "queue_ms=${dequeued - submitted} upload_enqueue_ms=$uploadMillis request_ms=$requestMillis " +
                    "total_ms=${SystemClock.elapsedRealtime() - submitted}")
                main.post {
                    if (event is RelayEvent.Transcript && polish == null) {
                        val setup = SpeechSetup(app)
                        if (setup.relay == device && route?.isCurrent() != false) setup.relayCheck = RelayCheck(null, event.path)
                    }
                    if (route?.isCurrent() != false) when (event) {
                        is RelayEvent.Transcript -> when {
                            payload == null -> RelayHealth.report(origin, null, ServiceHealthKind.SPEECH)
                            polish == null && event.text.isNotBlank() -> RelayHealth.report(origin, null, ServiceHealthKind.POLISH)
                            else -> RelayHealth.admitted(origin)
                        }
                        is RelayEvent.Failed -> when {
                            handle != 0L && event.failure in setOf(RelayFailure.HOST_FAILED, RelayFailure.TRANSLATION_FAILED,
                                RelayFailure.TIMEOUT, RelayFailure.BAD_RESPONSE) -> RelayHealth.admitted(origin)
                            else -> RelayHealth.report(origin, event.failure, ServiceHealthKind.SPEECH)
                        }
                        else -> Unit
                    }
                    onEvent(event)
                }
            } finally {
                if (!cloud) RelayProbe.leaveForeground()
            }
        }
    }

    private fun post(onEvent: (RelayEvent) -> Unit, event: RelayEvent) {
        main.post { onEvent(event) }
    }
}

internal val RelayFailure.hostMayReturn: Boolean
    get() = this == RelayFailure.UNREACHABLE || this == RelayFailure.NETWORK || this == RelayFailure.TIMEOUT

/** A failed refresh cannot release a handle. Retry until confirmed, denied, or out of time. */
internal fun confirmSelectionWithin(
    budgetMs: Long, validate: (Long) -> Unit, wait: (Long) -> Unit = Thread::sleep,
    now: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
) {
    val until = now() + budgetMs
    while (now() < until) {
        try {
            validate((until - now()).coerceAtLeast(1))
            return
        } catch (error: RelayException) {
            if (error.kind != "account-offline") throw error
            wait((until - now()).coerceIn(0, 250))
        }
    }
    throw RelayException("account-offline: could not confirm the current selection")
}

/** Retry admission only. Once admitted, a request is sent exactly once. */
internal fun <T> openAccountHost(
    retry: Boolean,
    reconnecting: () -> Unit,
    open: (admissionDeadline: Long?) -> T,
    wait: (Long) -> Unit = Thread::sleep,
    now: () -> Long = android.os.SystemClock::elapsedRealtime,
    validateSelection: ((Long) -> Unit)? = null,
): T {
    val deadline = now() + 120_000
    var delay = 1_000L
    var admissionDeadline: Long? = null
    while (true) {
        try {
            return open(admissionDeadline)
        } catch (e: RelayException) {
            val failure = RelayFailure.of(e)
            if (validateSelection != null && (failure == RelayFailure.NOT_APPROVED ||
                    (admissionDeadline != null && (failure.hostMayReturn || failure == RelayFailure.ACCOUNT_OFFLINE)))) {
                val until = admissionDeadline ?: (now() + 8_000L)
                admissionDeadline = until
                confirmSelectionWithin(until - now(), validateSelection, wait, now)
                if (now() + 350 >= until) throw RelayException("account-access: could not connect to the selected host")
                wait(350)
                continue
            }
            if (!retry || !failure.hostMayReturn || now() + delay >= deadline) throw e
            if (delay == 1_000L) reconnecting()
            wait(delay)
            delay = minOf(delay * 2, 5_000L)
        }
    }
}
