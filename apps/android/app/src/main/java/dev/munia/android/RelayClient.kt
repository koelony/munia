package dev.munia.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.Executors

/**
 * The longest take the current Munia Relay Host accepts in one request
 * (`MAX_PCM_BYTES` in the Host's `relay_wav.rs`). Raise it only with the Host.
 */
internal const val RELAY_HOST_MAX_SECONDS = 15

/** KoelRelay frames carry at most 1 MiB (`MAX_PAYLOAD_BYTES`). */
internal const val RELAY_MAX_REQUEST_BYTES = 1024 * 1024

internal sealed interface RelayEvent {
    data object Connecting : RelayEvent
    data object Sending : RelayEvent
    data class Connected(val path: String) : RelayEvent
    data class Transcript(val text: String, val path: String) : RelayEvent
    data class Failed(val failure: RelayFailure) : RelayEvent
}

/** Why a take cannot go to the Host as one request, or null when it fits. */
internal fun relayRejection(milliseconds: Int, bytes: Long): RelayFailure? =
    if (milliseconds > RELAY_HOST_MAX_SECONDS * 1000 || bytes > RELAY_MAX_REQUEST_BYTES) RelayFailure.TOO_LARGE else null

/**
 * Runs one Relay job at a time on a background thread and reports [RelayEvent]s on the main
 * thread. Each job opens a fresh authenticated session to the pinned Host and closes it after.
 */
internal object RelayClient {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    /** Authenticates the Host and waits for admission without sending audio. */
    fun check(context: Context, device: RelayDevice, onEvent: (RelayEvent) -> Unit) =
        run(context, device, null, onEvent)

    /**
     * Sends [wave] as one request and deletes it once read. The file is deleted even when the
     * job fails or the caller has gone away.
     */
    fun transcribe(context: Context, device: RelayDevice, wave: File, onEvent: (RelayEvent) -> Unit) =
        run(context, device, wave, onEvent)

    private fun run(context: Context, device: RelayDevice, wave: File?, onEvent: (RelayEvent) -> Unit) {
        val app = context.applicationContext
        worker.execute {
            val bytes = try {
                wave?.readBytes()
            } catch (_: Exception) {
                null
            } finally {
                wave?.delete()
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
                handle = RelayNative.open(PhoneIdentity.seed(app), device.hostEndpointId, device.locator)
                val path = RelayNative.path(handle)
                if (bytes == null) RelayEvent.Connected(path) else {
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
            post(onEvent, event)
        }
    }

    private fun post(onEvent: (RelayEvent) -> Unit, event: RelayEvent) {
        main.post { onEvent(event) }
    }
}
