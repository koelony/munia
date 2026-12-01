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
        invite: RelayInvite,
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
        val device = invite.device
        val body = requestBody(invite.token, deviceName)
        val lock = Any()
        var cancel = RelayNative.pairToken()
        Thread({
            var handle = 0L
            val outcome = try {
                handle = RelayNative.pairOpen(cancel, phoneSeed, device.hostEndpointId, device.locator, body)
                main.post { if (!cancelled.get()) onSent() }
                PairingOutcome.Replied(statusOf(RelayNative.pairAwait(handle)))
            } catch (error: RelayException) {
                when (error.kind) {
                    "no-answer" -> PairingOutcome.NoAnswer
                    // A closed or malformed reply: the Host may simply have hung up.
                    "protocol", "closed" -> PairingOutcome.Replied(PairingStatus.ERROR)
                    else -> PairingOutcome.Failed(RelayFailure.of(error))
                }
            } catch (_: Exception) {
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
            .put("token", RelayInvite.encodeToken(token))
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
        invite: RelayInvite,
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
