package dev.munia.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.Executors

/** The longest WAV the Munia Relay Host accepts in one request. Chunks stay at 28 s or less. */
internal const val RELAY_HOST_MAX_SECONDS = 30

/** The Host's per-request WAV cap, header included: 30 s of 16 kHz mono PCM16. */
internal const val RELAY_HOST_MAX_WAV_BYTES = 960_044

/**
 * What the bridge speaks, logged once per dictation session and connection test so field logs
 * show the transport: koel-relay 2ac02de's wire v1 over direct LAN QUIC with UDP GSO off.
 */
internal const val RELAY_TRANSPORT_NOTE = "koel-connect/1 (koel-relay 2ac02de wire v1), direct LAN QUIC, gso=off"

/** KoelRelay frames carry at most 1 MiB (`MAX_PAYLOAD_BYTES`). */
internal const val RELAY_MAX_REQUEST_BYTES = 1024 * 1024

internal sealed interface RelayEvent {
    data object Connecting : RelayEvent
    data object Reconnecting : RelayEvent
    data object Sending : RelayEvent
    data class Connected(val path: String, val updated: RelayDevice? = null) : RelayEvent
    data class Transcript(val text: String, val path: String) : RelayEvent
    data class Failed(val failure: RelayFailure) : RelayEvent
}

/** Why a chunk cannot go to the Host as one request, or null when it fits. */
internal fun relayRejection(milliseconds: Int, bytes: Long): RelayFailure? =
    if (milliseconds > RELAY_HOST_MAX_SECONDS * 1000 || bytes > RELAY_HOST_MAX_WAV_BYTES ||
        bytes > RELAY_MAX_REQUEST_BYTES) RelayFailure.TOO_LARGE else null

/**
 * Runs one Relay job at a time on a background thread and reports [RelayEvent]s on the main
 * thread. Each job opens a fresh authenticated session to the pinned Host and closes it after.
 */
internal object RelayClient {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    /** Authenticates the Host and waits for admission without sending audio. */
    fun check(context: Context, device: RelayDevice, retry: Boolean = true, onEvent: (RelayEvent) -> Unit) {
        MuniaLog.i("Relay transport: $RELAY_TRANSPORT_NOTE")
        run(context, device, null, retry = retry, onEvent = onEvent)
    }

    /**
     * Sends [wave] as one request. Jobs run one at a time in submission order, so chunks reach the
     * Mac in recording order. The file is deleted once read unless [keepFile] is set, in which case
     * the caller deletes it (for example after a retry); a file deleted before its turn fails the
     * job without sending anything.
     */
    fun transcribe(context: Context, device: RelayDevice, wave: File, keepFile: Boolean = false,
        onEvent: (RelayEvent) -> Unit) = run(context, device, wave, keepFile, onEvent = onEvent)

    fun translate(context: Context, device: RelayDevice, text: String, target: TranslationLanguage,
        onEvent: (RelayEvent) -> Unit) {
        val bytes = translationPayload(text, target)
        if (bytes.size > RELAY_MAX_REQUEST_BYTES) return post(onEvent, RelayEvent.Failed(RelayFailure.TOO_LARGE))
        run(context, device, null, payload = bytes, onEvent = onEvent)
    }

    private fun run(context: Context, device: RelayDevice, wave: File?, keepFile: Boolean = false, payload: ByteArray? = null, retry: Boolean = true,
        onEvent: (RelayEvent) -> Unit) {
        val app = context.applicationContext
        worker.execute {
            val bytes = try {
                payload ?: wave?.readBytes()
            } catch (_: Exception) {
                null
            } finally {
                if (!keepFile) wave?.delete()
            }
            if (wave != null && bytes == null) return@execute post(onEvent, RelayEvent.Failed(RelayFailure.OTHER))
            if (!RelayNative.available) return@execute post(onEvent, RelayEvent.Failed(RelayFailure.UNAVAILABLE))
            val job = if (bytes == null) "check" else "request"
            MuniaLog.i("Relay $job start: host=${MuniaLog.short(device.hostEndpointId)} at ${device.locator}, " +
                "${bytes?.size ?: 0} bytes")
            val started = android.os.SystemClock.elapsedRealtime()
            post(onEvent, RelayEvent.Connecting)
            var handle = 0L
            val event = try {
                handle = if (BuildConfig.DEBUG && device.locator.startsWith("https://")) {
                    requireAccountRelaySession(app)
                    val seed = PhoneIdentity.accountSeed(app)
                    val ca = bundledRelayCa(app)
                    val setup = SpeechSetup(app)
                    openAccountHost(
                        retry = retry,
                        reconnecting = { post(onEvent, RelayEvent.Reconnecting) },
                        open = {
                            if (setup.relay != device || (keepFile && wave?.exists() == false))
                                throw RelayException("invalid-pairing: job or host changed")
                            val direct = accountDirectLocators(app, device.hostEndpointId)
                            val handle = direct?.let {
                                try {
                                    RelayNative.open(seed, device.hostEndpointId, it)
                                } catch (error: RelayException) {
                                    if (!RelayFailure.of(error).hostMayReturn) throw error
                                    null
                                }
                            }
                            handle ?: RelayNative.openCloud(seed, device.hostEndpointId, device.locator, ca)
                        },
                    )
                } else RelayNative.open(PhoneIdentity.seed(app), device.hostEndpointId, device.nativeLocators)
                val path = RelayNative.path(handle)
                if (BuildConfig.DEBUG) AccountPresence.observed(app, path)
                if (bytes == null) {
                    // Older hosts reject this optional request after successful admission.
                    val updated = try {
                        val request = """{"v":1,"kind":"locators"}""".toByteArray()
                        val reply = RelayDevice.parse(RelayNative.request(handle, request))
                        val discovered = reply.takeIf { it.hostEndpointId == device.hostEndpointId }
                            ?.copy(hostName = device.hostName)
                        if (device.locator.startsWith("https://")) {
                            discovered?.let { rememberAccountLocators(app, it) }
                            null
                        } else discovered
                    } catch (error: RelayException) {
                        if (device.locator.startsWith("https://")) throw error
                        null
                    } catch (_: IllegalArgumentException) { null }
                    RelayEvent.Connected(path, updated)
                } else {
                    if (BuildConfig.DEBUG && device.locator.startsWith("https://") &&
                        (SpeechSetup(app).relay != device || (keepFile && wave?.exists() == false))) {
                        throw RelayException("invalid-pairing: job or host changed")
                    }
                    post(onEvent, RelayEvent.Sending)
                    RelayEvent.Transcript(RelayNative.request(handle, bytes), path)
                }
            } catch (error: Exception) {
                MuniaLog.i("Relay error: ${error.javaClass.simpleName} kind=${(error as? RelayException)?.kind ?: "-"}")
                RelayEvent.Failed(RelayFailure.of(error))
            } finally {
                if (handle != 0L) RelayNative.close(handle)
            }
            val took = android.os.SystemClock.elapsedRealtime() - started
            MuniaLog.i(when (event) {
                is RelayEvent.Transcript -> "Relay $job done: ${event.path}, $took ms, reply ${event.text.length} chars"
                is RelayEvent.Connected -> "Relay $job done: ${event.path}, $took ms, admitted"
                is RelayEvent.Failed -> "Relay $job failed: ${event.failure.kind} after $took ms"
                else -> "Relay $job ended after $took ms"
            })
            main.post {
                if (event is RelayEvent.Transcript) {
                    val setup = SpeechSetup(app)
                    if (setup.relay == device) setup.relayCheck = RelayCheck(null, event.path)
                }
                onEvent(event)
            }
        }
    }

    private fun post(onEvent: (RelayEvent) -> Unit, event: RelayEvent) {
        main.post { onEvent(event) }
    }
}

internal val RelayFailure.hostMayReturn: Boolean
    get() = this == RelayFailure.UNREACHABLE || this == RelayFailure.NETWORK || this == RelayFailure.TIMEOUT

/** Retry admission only. Once admitted, a request is sent exactly once. */
internal fun openAccountHost(
    retry: Boolean,
    reconnecting: () -> Unit,
    open: () -> Long,
    wait: (Long) -> Unit = Thread::sleep,
    now: () -> Long = android.os.SystemClock::elapsedRealtime,
): Long {
    val deadline = now() + 120_000
    var delay = 1_000L
    while (true) {
        try {
            return open()
        } catch (e: RelayException) {
            if (!retry || !RelayFailure.of(e).hostMayReturn || now() + delay >= deadline) throw e
            if (delay == 1_000L) reconnecting()
            wait(delay)
            delay = minOf(delay * 2, 5_000L)
        }
    }
}
