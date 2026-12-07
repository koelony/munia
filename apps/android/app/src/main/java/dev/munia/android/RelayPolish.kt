package dev.munia.android

import android.content.Context
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

internal const val RELAY_POLISH_MAX_TEXT_BYTES = 16 * 1024
internal const val RELAY_POLISH_ADMISSION_TIMEOUT_MS = 25_000L

/** Desktop gives its provider 15 s plus 8 s per started KiB, capped at 120 s. */
internal fun polishRequestTimeoutMillis(textBytes: Int): Long? {
    if (textBytes !in 1..RELAY_POLISH_MAX_TEXT_BYTES) return null
    val kib = (textBytes + 1023) / 1024
    return (minOf(120, 15 + 8 * kib) + 3) * 1000L
}

internal class PolishRequest(val payload: ByteArray, val timeoutMillis: Long)

internal fun polishPayload(text: String): PolishRequest? {
    val timeout = polishRequestTimeoutMillis(text.toByteArray(Charsets.UTF_8).size) ?: return null
    val payload = JSONObject().put("v", 1).put("kind", "polish").put("text", text)
        .toString().toByteArray(Charsets.UTF_8)
    return PolishRequest(payload, timeout)
}

internal enum class RawDictationReason {
    POLISH_FAILED, TIMED_OUT, TOO_LONG, CANCELLED, HOST_CHANGED, TRANSCRIPTION_GAP,
    UPDATE_HOST, NOT_CONFIGURED, HOST_BUSY,
}

internal data class PolishResponse(val text: String? = null, val failure: RawDictationReason? = null)

internal fun readPolishResponse(reply: String): PolishResponse {
    val response = runCatching { JSONObject(reply) }.getOrNull()
    if (response?.has("error") == true) {
        return PolishResponse(failure = when (response.opt("error")) {
            "not_configured" -> RawDictationReason.NOT_CONFIGURED
            "busy" -> RawDictationReason.HOST_BUSY
            "timeout" -> RawDictationReason.TIMED_OUT
            else -> RawDictationReason.POLISH_FAILED
        })
    }
    val text = response?.opt("text") as? String
    return if (text.isNullOrBlank() || polishRequestTimeoutMillis(text.toByteArray(Charsets.UTF_8).size) == null)
        PolishResponse(failure = RawDictationReason.POLISH_FAILED)
    else PolishResponse(text)
}

internal data class DictationResult(val text: String, val rawReason: RawDictationReason? = null)

/** The route and authenticated account in use when the recording started. */
internal class DictationRoute(
    context: Context,
    private val device: RelayDevice,
    private val active: () -> Boolean = { true },
) {
    private val app = context.applicationContext
    private val account = if (device.locator.startsWith("https://")) accountPreferences(app) else null
    private val session = account?.getString("token", null)

    fun isCurrent(): Boolean = active() && SpeechSetup(app).relay == device &&
        (account == null || (session != null && account.getString("token", null) == session))
}

/** Shares the deadline and cancellation state between the panel and its Relay worker. */
internal class PolishAttempt(
    private val raw: String,
    private val requestTimeoutMillis: Long,
    private val now: () -> Long,
    private val sameRoute: () -> Boolean,
) {
    @Volatile private var deadline = now() + RELAY_POLISH_ADMISSION_TIMEOUT_MS
    private val settled = AtomicBoolean()

    fun timeLeftMillis() = (deadline - now()).coerceAtLeast(0)

    fun remainingMillis(): Long {
        if (settled.get() || !sameRoute()) throw RelayException("invalid-pairing: polish route changed or request ended")
        return timeLeftMillis().takeIf { it > 0 } ?: throw RelayException("timeout: polish deadline exceeded")
    }

    fun beginRequest(): Long {
        remainingMillis()
        deadline = now() + requestTimeoutMillis
        return remainingMillis()
    }

    fun complete(answer: String?, failure: RawDictationReason? = null): DictationResult? {
        if (!settled.compareAndSet(false, true)) return null
        val fallback = when {
            failure == RawDictationReason.CANCELLED -> failure
            !sameRoute() -> RawDictationReason.HOST_CHANGED
            timeLeftMillis() == 0L -> RawDictationReason.TIMED_OUT
            failure != null -> failure
            answer.isNullOrBlank() -> RawDictationReason.POLISH_FAILED
            else -> null
        }
        return if (fallback == null) DictationResult(checkNotNull(answer)) else DictationResult(raw, fallback)
    }

    fun abandon() {
        settled.set(true)
    }
}
