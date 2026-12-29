package dev.munia.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal const val ACCOUNT_GATE_BUDGET_MS = 5_000L

internal class RelayRequestTiming {
    var reused = false
    var accountCached: Boolean? = null
    var accountMillis = 0L
    var connectMillis = 0L
}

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
    data object WaitingForConnection : RelayEvent
    data object Sending : RelayEvent
    data object NoSpeech : RelayEvent
    data object CheckCancelled : RelayEvent
    data class Connected(val path: String, val updated: RelayDevice? = null) : RelayEvent
    data class Transcript(val text: String, val path: String) : RelayEvent
    data class Failed(
        val failure: RelayFailure, val admissionExpired: Boolean = false, val quotaResetAt: java.time.Instant? = null,
    ) : RelayEvent {
        fun advice(context: Context, locator: String) = if (failure == RelayFailure.HOSTED_QUOTA)
            cloudQuotaAdvice(context, quotaResetAt) else failure.advice(context, locator)
    }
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
     * job without sending anything. [chunk] names its place in a hold, so that Koelony Cloud counts it once
     * even if it heard the same audio another way.
     */
    fun transcribe(context: Context, device: RelayDevice, wave: File, keepFile: Boolean = false,
        route: DictationRoute? = null, chunk: String? = null, onEvent: (RelayEvent) -> Unit) =
        run(context, device, wave, keepFile, route = route, chunk = chunk, onEvent = onEvent)

    /**
     * Quick text (plan `hold-to-talk`): sends a copy of the open chunk, which will be sent again when it is
     * finished. Paired devices only, because Koelony Cloud would count the same words each time. A failure is
     * not reported as a connection problem. The finished chunk finds out for itself.
     */
    fun listen(context: Context, device: RelayDevice, wave: ByteArray, route: DictationRoute, onEvent: (RelayEvent) -> Unit): () -> Unit {
        require(!device.isHosted) { "Quick text would be charged again." }
        return run(context, device, null, retry = false, quick = wave, route = route, onEvent = onEvent)
    }

    fun translate(context: Context, device: RelayDevice, text: String, target: TranslationLanguage,
        route: DictationRoute? = null, onEvent: (RelayEvent) -> Unit): () -> Unit {
        val bytes = translationPayload(text, target, route?.dictionary)
        if (bytes.size > RELAY_MAX_REQUEST_BYTES) {
            val failure = if (device.isHosted) RelayFailure.HOSTED_TOO_LARGE else RelayFailure.TOO_LARGE
            post(onEvent, RelayEvent.Failed(failure))
            return {}
        }
        return run(context, device, null, payload = bytes, route = route,
            continuation = route?.receipts?.forText(text), onEvent = onEvent)
    }

    fun polish(context: Context, route: DictationRoute, payload: ByteArray, attempt: PolishAttempt,
        onEvent: (RelayEvent) -> Unit) =
        run(context, checkNotNull(route.origin.device), null, payload = payload, retry = false, polish = attempt,
            route = route, continuation = route.receipts?.forText(attempt.raw), onEvent = onEvent)

    private fun run(context: Context, device: RelayDevice, wave: File?, keepFile: Boolean = false, payload: ByteArray? = null, retry: Boolean = true,
        polish: PolishAttempt? = null, route: DictationRoute? = null,
        continuation: String? = null, quick: ByteArray? = null, chunk: String? = null,
        onEvent: (RelayEvent) -> Unit): () -> Unit {
        val app = context.applicationContext
        val hosted = device.isHosted
        val cloud = BuildConfig.CLOUD_INTEGRATION && device.locator.startsWith("https://")
        val executor = when {
            cloud -> CloudInput.worker
            polish != null -> polishWorker
            else -> worker
        }
        val submitted = SystemClock.elapsedRealtime()
        val watch = polish == null && quick == null
        val result = RelayJobResult(main, onEvent, watch)
        if (watch) result.awaitConnection()
        executor.execute {
            try {
                if (result.ended) {
                    if (!keepFile) wave?.delete()
                    return@execute
                }
                val origin = route?.origin ?: RelayHealth.origin(app, device)
                val dequeued = SystemClock.elapsedRealtime()
                val bytes = try {
                    payload ?: quick ?: wave?.readBytes()
                } catch (_: Exception) {
                    null
                } finally {
                    if (!keepFile) wave?.delete()
                }
                if (bytes == null) return@execute result.finish(RelayEvent.Failed(RelayFailure.OTHER))
                val speech = wave != null || quick != null
                val voice = if (speech) {
                    val rejection = relayRejection(0, bytes.size.toLong())
                    if (rejection != null) {
                        val failure = if (hosted) RelayFailure.HOSTED_TOO_LARGE else rejection
                        return@execute result.finish(RelayEvent.Failed(failure))
                    }
                    val activity = RelayVoice.measure(bytes)
                        ?: return@execute result.finish(RelayEvent.Failed(RelayFailure.BAD_RESPONSE))
                    val check = SpeechCheck.check(app, bytes, activity)
                    if (quick == null) MuniaLog.i("${if (hosted) "Hosted" else "Relay"} voice check: duration_ms=${activity.durationMs} " +
                        "peak_dbfs=${activity.peakDb.toInt()} loud_dbfs=${activity.loudDb.toInt()} noise_dbfs=${activity.noiseFloorDb.toInt()} " +
                        "voiced_ms=${activity.voicedMs} speech_run_ms=${check.heard?.longestMs ?: -1} " +
                        "checked_ms=${check.heard?.checkedMs ?: -1} check_ms=${check.tookMs} " +
                        "by=${if (check.heard == null) "loudness" else "detector"} decision=${if (check.speech) "speech" else "no_speech"}")
                    if (!check.speech) {
                        if (quick == null) activity.logNoWords("app_check")
                        return@execute result.finish(RelayEvent.NoSpeech)
                    }
                    activity
                } else null
                if (!hosted && !RelayNative.available) return@execute result.finish(RelayEvent.Failed(RelayFailure.UNAVAILABLE))
                if (!cloud && !hosted) RelayProbe.enterForeground()
                var handle = 0L
                try {
                    val job = when {
                        polish != null -> "polish"
                        quick != null -> "quick"
                        payload != null -> "translate"
                        else -> "speech"
                    }
                    val started = SystemClock.elapsedRealtime()
                    var path = "unknown"
                    val timing = RelayRequestTiming()
                    var requestMillis = 0L
                    var uploadMillis = -1L
                    var suppressedEcho = false
                    fun ensureCurrentRoute() {
                        if (result.ended) throw RelayException("timeout: job expired")
                        if (route?.isCurrentOnWorker() == false) {
                            if (hosted) throw RelayException(RelayFailure.HOSTED_SIGN_IN.kind)
                            throw RelayException("invalid-pairing: dictation route changed")
                        }
                        polish?.remainingMillis()
                    }
                    val event = try {
                        ensureCurrentRoute()
                        val transport = if (hosted) {
                            hostedTransport(app, origin, route?.receipts, continuation, route?.hostedDictionary, chunk)
                        } else {
                            handle = if (cloud) {
                                CloudInput.connect(app, origin, retry,
                                    remaining = { polish?.remainingMillis() ?: ACCOUNT_GATE_BUDGET_MS },
                                    ensureCurrent = ::ensureCurrentRoute, timing = timing,
                                    reconnecting = { result.status(RelayEvent.WaitingForConnection) })
                            } else {
                                val connecting = SystemClock.elapsedRealtime()
                                openAccountHost(retry, { result.status(RelayEvent.WaitingForConnection) }, open = {
                                    ensureCurrentRoute()
                                    RelayNative.open(PhoneIdentity.seed(app), device.hostEndpointId, device.nativeLocators)
                                }).also {
                                    timing.connectMillis = SystemClock.elapsedRealtime() - connecting
                                }
                            }
                            RelayHostTransport(handle)
                        }
                        ensureCurrentRoute()
                        path = if (hosted) "hosted" else RelayNative.path(handle)
                        fun accountStillSelected() = RelayHealth.origin(app, device) == origin && SpeechSetup(app).relay == device
                        if ((cloud || hosted) && (!accountStillSelected() || (keepFile && wave?.exists() == false))) {
                            throw RelayException("invalid-pairing: job or host changed")
                        }
                        val requestTimeout = polish?.beginRequest() ?: QUICK_REQUEST_MS.takeIf { quick != null }
                        ensureCurrentRoute()
                        if (!result.sending()) throw RelayException("timeout: admission expired")
                        val sending = SystemClock.elapsedRealtime()
                        val reply = try {
                            val contentType = if (speech) "audio/wav" else "application/json"
                            val words = if (speech && !hosted) route?.speechWords else null
                            transport.request(if (words == null) bytes else withSpeechWords(bytes, words), contentType, requestTimeout, result::registerCancel)
                        } finally {
                            requestMillis = SystemClock.elapsedRealtime() - sending
                            if (!hosted) uploadMillis = RelayNative.uploadMillis(handle)
                        }
                        if ((cloud || hosted) && !accountStillSelected())
                            throw RelayException("invalid-pairing: job or host changed")
                        if (hosted) ensureCurrentRoute()
                        suppressedEcho = voice?.suppressesCantoneseEcho(reply) == true
                        if (quick == null && (suppressedEcho || reply.isBlank())) voice?.logNoWords("service")
                        RelayEvent.Transcript(if (suppressedEcho) "" else reply, path)
                    } catch (error: Exception) {
                        MuniaLog.i("Relay error: ${error.javaClass.simpleName} kind=${(error as? RelayException)?.kind ?: "-"}")
                        val failure = RelayFailure.of(error)
                        RelayEvent.Failed(if (payload != null && polish == null && failure == RelayFailure.HOST_FAILED)
                            RelayFailure.TRANSLATION_FAILED else failure, quotaResetAt = (error as? RelayException)?.quotaResetAt)
                    }
                    val failure = (event as? RelayEvent.Failed)?.failure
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
                    result.finish(event) {
                        if (route != null && event is RelayEvent.Failed && event.quotaResetAt != null) {
                            route.quotaResetAt = event.quotaResetAt
                        }
                        if (!hosted && quick == null) when (event) {
                            is RelayEvent.Transcript -> when {
                                payload == null -> RelayHealth.report(origin, null, ServiceHealthKind.SPEECH)
                                polish == null && event.text.isNotBlank() -> RelayHealth.report(origin, null, ServiceHealthKind.POLISH)
                                else -> RelayHealth.admitted(origin)
                            }
                            is RelayEvent.Failed -> when {
                                handle != 0L && event.failure in setOf(RelayFailure.HOST_FAILED, RelayFailure.TRANSLATION_FAILED,
                                    RelayFailure.BAD_RESPONSE) -> RelayHealth.admitted(origin)
                                else -> RelayHealth.report(origin, event.failure, ServiceHealthKind.SPEECH)
                            }
                            else -> Unit
                        }
                    }
                    if (cloud) CloudInput.finished(app, failure)
                    if (event is RelayEvent.Transcript && polish == null && quick == null && !result.expired) {
                        val setup = SpeechSetup(app)
                        if (setup.relay == device && route?.isCurrentOnWorker() != false) setup.relayCheck = RelayCheck(null, event.path)
                    }
                } finally {
                    if (!cloud && !hosted) {
                        try {
                            if (handle != 0L) RelayNative.close(handle)
                        } finally {
                            RelayProbe.leaveForeground()
                        }
                    }
                }
            } catch (error: Exception) {
                result.finish(RelayEvent.Failed(RelayFailure.of(error)))
            }
        }
        return result::cancel
    }

    private fun post(onEvent: (RelayEvent) -> Unit, event: RelayEvent) {
        main.post { onEvent(event) }
    }
}

internal const val RELAY_VOICE_CONNECTION_MS = 45_000L
/** Quick text this late is no longer quick, and the finished chunk waits behind it. */
private const val QUICK_REQUEST_MS = 6_000L
private const val RELAY_VOICE_RESULT_MS = 245_000L // Allow the native 240 s request budget to report first.

/** The worker must win admission before sending, and every take has one terminal event. */
internal class RelayJobDeadline(
    private val now: () -> Long,
    private val connectionMillis: Long,
) {
    enum class Stage { CONNECTING, SENDING, DONE, EXPIRED }
    private val stage = AtomicReference(Stage.CONNECTING)
    private val connectBy = now() + connectionMillis
    val ended get() = stage.get().let { it == Stage.DONE || it == Stage.EXPIRED }
    val expired get() = stage.get() == Stage.EXPIRED
    val connecting get() = stage.get() == Stage.CONNECTING

    fun startSending(): Boolean = now() < connectBy && stage.compareAndSet(Stage.CONNECTING, Stage.SENDING)
    fun expire(expected: Stage): Boolean = stage.compareAndSet(expected, Stage.EXPIRED)

    fun finish(): Boolean =
        stage.compareAndSet(Stage.CONNECTING, Stage.DONE) || stage.compareAndSet(Stage.SENDING, Stage.DONE)
}

private class RelayJobResult(private val main: Handler, private val onEvent: (RelayEvent) -> Unit, private val watch: Boolean) {
    private val deadline = RelayJobDeadline(SystemClock::elapsedRealtime, if (watch) RELAY_VOICE_CONNECTION_MS else Long.MAX_VALUE / 2)
    private val waitingNotice = Runnable { if (deadline.connecting) onEvent(RelayEvent.WaitingForConnection) }
    private val connectionTimeout = Runnable {
        if (deadline.expire(RelayJobDeadline.Stage.CONNECTING)) {
            MuniaLog.i("Relay voice outcome=timeout stage=admission")
            onEvent(RelayEvent.Failed(RelayFailure.TIMEOUT, admissionExpired = true))
        }
    }
    private val cancelRequest = AtomicReference<(() -> Unit)?>(null)
    private val requestTimeout = Runnable {
        if (deadline.expire(RelayJobDeadline.Stage.SENDING)) {
            cancelRequest.getAndSet(null)?.invoke()
            MuniaLog.i("Relay voice outcome=timeout stage=request")
            onEvent(RelayEvent.Failed(RelayFailure.TIMEOUT))
        }
    }

    val ended get() = deadline.ended
    val expired get() = deadline.expired

    fun registerCancel(cancel: () -> Unit) {
        cancelRequest.set(cancel)
        if (ended) cancelRequest.getAndSet(null)?.invoke()
    }

    fun cancel() {
        deadline.finish()
        cancelRequest.getAndSet(null)?.invoke()
        main.removeCallbacks(connectionTimeout)
        main.removeCallbacks(requestTimeout)
        main.removeCallbacks(waitingNotice)
    }

    fun awaitConnection() {
        main.postDelayed(waitingNotice, 150)
        main.postDelayed(connectionTimeout, RELAY_VOICE_CONNECTION_MS)
    }

    fun status(event: RelayEvent) {
        main.post { if (deadline.connecting) onEvent(event) }
    }

    fun sending(): Boolean {
        if (!deadline.startSending()) {
            if (watch) main.post(connectionTimeout)
            return false
        }
        main.removeCallbacks(connectionTimeout)
        main.removeCallbacks(waitingNotice)
        if (watch) main.postDelayed(requestTimeout, RELAY_VOICE_RESULT_MS)
        main.post { if (!ended) onEvent(RelayEvent.Sending) }
        return true
    }

    fun finish(event: RelayEvent, before: () -> Unit = {}) {
        main.post {
            if (deadline.finish()) {
                cancelRequest.set(null)
                main.removeCallbacks(connectionTimeout)
                main.removeCallbacks(requestTimeout)
                main.removeCallbacks(waitingNotice)
                try {
                    before()
                } finally {
                    onEvent(event)
                }
            }
        }
    }
}

internal val RelayFailure.hostMayReturn: Boolean
    get() = this in setOf(RelayFailure.UNREACHABLE, RelayFailure.NETWORK, RelayFailure.TIMEOUT,
        RelayFailure.HOST_OFFLINE, RelayFailure.ACCOUNT_OFFLINE)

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
    var checkedSelection = false
    while (true) {
        try {
            return open(admissionDeadline)
        } catch (e: RelayException) {
            val failure = RelayFailure.of(e)
            if (validateSelection != null && failure == RelayFailure.NOT_APPROVED && !checkedSelection) {
                checkedSelection = true
                // The host can refresh its allowlist while we recheck the selection.
                // Keep the minimum interval from denial without delaying a slow check twice.
                val retryAt = now() + 1_500L
                validateSelection(ACCOUNT_GATE_BUDGET_MS)
                val checkedAt = now()
                admissionDeadline = checkedAt + 12_000L
                if (checkedAt < retryAt) wait(retryAt - checkedAt)
                continue
            }
            if (!retry || !failure.hostMayReturn || now() + delay >= deadline) throw e
            if (delay == 1_000L) reconnecting()
            wait(delay)
            delay = minOf(delay * 2, 5_000L)
        }
    }
}
