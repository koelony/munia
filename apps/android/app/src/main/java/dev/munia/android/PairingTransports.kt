package dev.munia.android

import android.os.Handler
import android.os.Looper
import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONObject
import java.io.StringReader
import java.util.concurrent.atomic.AtomicBoolean

/** Protocol 2 over KoelRelay's pairing ALPN, through the Rust bridge. */
internal object RelayPairingTransport : PairingTransport {
    private val main = Handler(Looper.getMainLooper())

    override fun request(
        payload: RelayPairingPayload,
        phoneSeed: ByteArray,
        deviceName: String,
        onSent: () -> Unit,
        onDone: (PairingOutcome) -> Unit,
    ): () -> Unit {
        val cancelled = AtomicBoolean(false)
        if (!RelayNative.available) {
            main.post { onDone(PairingOutcome.Failed(RelayFailure.UNAVAILABLE)) }
            return { cancelled.set(true) }
        }
        val device = payload.device
        val body = requestBody(payload.token, deviceName)
        val lock = Any()
        var cancel = RelayNative.pairToken()
        MuniaLog.i("Pairing request start: host=${MuniaLog.short(device.hostEndpointId)} at ${device.locator}")
        val started = android.os.SystemClock.elapsedRealtime()
        Thread({
            var handle = 0L
            val outcome = try {
                handle = RelayNative.pairOpen(cancel, phoneSeed, device.hostEndpointId, device.nativeLocators, body)
                main.post { if (!cancelled.get()) onSent() }
                PairingOutcome.Replied(statusOf(RelayNative.pairAwait(handle)))
            } catch (error: RelayException) {
                MuniaLog.i("Pairing error: kind=${error.kind}")
                when (error.kind) {
                    "no-answer" -> PairingOutcome.NoAnswer
                    // A closed or malformed reply: the Host may simply have hung up.
                    "protocol", "closed" -> PairingOutcome.Replied(PairingStatus.ERROR)
                    else -> PairingOutcome.Failed(RelayFailure.of(error))
                }
            } catch (error: Exception) {
                MuniaLog.i("Pairing error: ${error.javaClass.simpleName}")
                PairingOutcome.Failed(RelayFailure.OTHER)
            } finally {
                body.fill(0)
                phoneSeed.fill(0)
                if (handle != 0L) RelayNative.pairClose(handle)
                synchronized(lock) {
                    RelayNative.pairDropToken(cancel)
                    cancel = 0L
                }
            }
            val took = android.os.SystemClock.elapsedRealtime() - started
            MuniaLog.i("Pairing request ended after $took ms: " + when (outcome) {
                is PairingOutcome.Replied -> "status=${outcome.status.wire}"
                PairingOutcome.NoAnswer -> "no answer"
                is PairingOutcome.Failed -> "failed kind=${outcome.failure.kind}"
            } + if (cancelled.get()) " (cancelled)" else "")
            main.post { if (!cancelled.get()) onDone(outcome) }
        }, "munia-pairing").start()
        return {
            cancelled.set(true)
            synchronized(lock) { if (cancel != 0L) RelayNative.pairCancel(cancel) }
        }
    }

    /** `{"token","deviceName","platform":"android"}` as UTF-8; the caller wipes it after sending. */
    private fun requestBody(token: ByteArray, deviceName: String): ByteArray {
        val json = JSONObject()
            .put("token", RelayPairingPayload.encodeToken(token))
            .put("deviceName", deviceName)
            .put("platform", "android")
        token.fill(0)
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    /** Reads `{"status": ...}`; anything else is an error reply. */
    private fun statusOf(reply: ByteArray): PairingStatus = try {
        JsonReader(StringReader(String(reply, Charsets.UTF_8))).use { reader ->
            var status: String? = null
            reader.beginObject()
            while (reader.hasNext()) {
                if (reader.nextName() == "status" && reader.peek() == JsonToken.STRING) status = reader.nextString()
                else reader.skipValue()
            }
            reader.endObject()
            PairingStatus.of(status)
        }
    } catch (_: Exception) {
        PairingStatus.ERROR
    }
}

/**
 * Debug-only stand-in that replays a chosen outcome, for reviewing the pairing screens without a
 * Mac. Only the debug manifest's `munia-preview://pair` link reaches it, and the screen never saves
 * a preview result.
 */
internal class PreviewPairingTransport(private val outcome: PairingOutcome?) : PairingTransport {
    private val main = Handler(Looper.getMainLooper())

    override fun request(
        payload: RelayPairingPayload,
        phoneSeed: ByteArray,
        deviceName: String,
        onSent: () -> Unit,
        onDone: (PairingOutcome) -> Unit,
    ): () -> Unit {
        phoneSeed.fill(0)
        val sent = Runnable(onSent)
        val done = Runnable { outcome?.let(onDone) }
        main.postDelayed(sent, 700)
        if (outcome != null) main.postDelayed(done, 2500)
        return {
            main.removeCallbacks(sent)
            main.removeCallbacks(done)
        }
    }

    companion object {
        /** `waiting` never answers; the rest replay that Host reply or client outcome. */
        fun of(name: String?): PreviewPairingTransport = PreviewPairingTransport(when (name) {
            "approved" -> PairingOutcome.Replied(PairingStatus.APPROVED)
            "denied" -> PairingOutcome.Replied(PairingStatus.DENIED)
            "expired" -> PairingOutcome.Replied(PairingStatus.EXPIRED)
            "invalid_token" -> PairingOutcome.Replied(PairingStatus.INVALID_TOKEN)
            "busy" -> PairingOutcome.Replied(PairingStatus.BUSY)
            "error" -> PairingOutcome.Replied(PairingStatus.ERROR)
            "noanswer" -> PairingOutcome.NoAnswer
            "unreachable" -> PairingOutcome.Failed(RelayFailure.UNREACHABLE)
            else -> null
        })
    }
}
