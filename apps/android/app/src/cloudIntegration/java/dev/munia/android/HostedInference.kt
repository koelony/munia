package dev.munia.android

import android.content.Context
import android.os.SystemClock
import java.io.IOException
import java.io.InterruptedIOException
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONObject

internal const val HOSTED_HOST_ID = "koel-cloud"
internal val hostedHost = RelayDevice("hosted:", HOSTED_HOST_ID, "Koelony Cloud")
internal val RelayDevice.isHosted: Boolean
    get() = locator == hostedHost.locator && hostEndpointId == HOSTED_HOST_ID

internal fun RelayDevice.newDictationReceipts(): DictationReceipts? =
    if (isHosted) HostedDictationReceipts() else null

private const val DICTATION_HEADER = "x-koel-dictation"
private const val CAPABILITIES_JSON = """{"v":1,"kind":"capabilities"}"""

internal enum class HostedError(val status: Int, val code: String, val failure: RelayFailure) {
    INVALID_REQUEST(400, "invalid_request", RelayFailure.HOSTED_INVALID),
    UNAUTHENTICATED(401, "unauthenticated", RelayFailure.HOSTED_SIGN_IN),
    PLAN_REQUIRED(402, "plan_required", RelayFailure.HOSTED_PLAN),
    QUOTA_EXHAUSTED(402, "quota_exhausted", RelayFailure.HOSTED_QUOTA),
    KIND_UNAVAILABLE(403, "kind_not_available", RelayFailure.HOSTED_KIND),
    TOO_LARGE(413, "too_large", RelayFailure.HOSTED_TOO_LARGE),
    HANDLER_FAILED(422, "handler_failed", RelayFailure.HOSTED_FAILED),
    RATE_LIMITED(429, "rate_limited", RelayFailure.HOSTED_LIMIT),
    BUSY(503, "busy", RelayFailure.HOSTED_BUSY),
    UNAVAILABLE(503, "unavailable", RelayFailure.HOSTED_UNAVAILABLE);

    companion object {
        fun read(status: Int, body: String): HostedError? {
            val code = runCatching { JSONObject(body).optString("error") }.getOrNull()
            return entries.firstOrNull { it.status == status && it.code == code }
                ?: if (status == 402) PLAN_REQUIRED else entries.lastOrNull { it.status == status }
        }
    }
}

internal fun quotaResetAt(body: String): Instant? = runCatching {
    Instant.parse(JSONObject(body).getString("resets_at"))
}.getOrNull()

internal fun hostedRetryDelay(header: String?, wallTime: Long): Long? {
    val value = header?.trim().orEmpty()
    value.toLongOrNull()?.takeIf { it >= 0 }?.let { return TimeUnit.SECONDS.toMillis(it) }
    return runCatching {
        val date = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        (date - wallTime).coerceAtLeast(0)
    }.getOrNull()
}

/** Shared by concurrent requests for the same saved session. No request is replayed. */
internal class HostedBackoff(private val now: () -> Long) {
    private var until = 0L
    private var failure = RelayFailure.HOSTED_UNAVAILABLE

    @Synchronized fun current(): RelayFailure? = failure.takeIf { now() < until }

    @Synchronized fun throttle(delay: Long, reason: RelayFailure) {
        val time = now()
        val notBefore = time + delay.coerceAtMost(Long.MAX_VALUE - time)
        if (notBefore > until) {
            until = notBefore
            failure = reason
        }
    }
}

// One session shares backoff and capability negotiation across the keyboard and bubble.
// Closing it also rejects work queued just before sign-out.
internal class HostedSession(private val now: () -> Long = SystemClock::elapsedRealtime) {
    val backoff = HostedBackoff(now)
    private val calls = mutableSetOf<Call>()
    private val links = mutableSetOf<LiveLink>()
    @Volatile private var closed = false
    private var checkedAt = 0L
    private var dictionary = false
    private var pronunciations = false
    private var speechDictionary = false
    private var live = false
    private var checked = false

    fun checkActive() {
        if (closed) throw RelayException(RelayFailure.HOSTED_SIGN_IN.kind)
    }

    @Synchronized fun register(call: Call) {
        checkActive()
        calls.add(call)
    }

    @Synchronized fun remove(call: Call) { calls.remove(call) }

    @Synchronized fun register(link: LiveLink) {
        if (closed) link.close() else links.add(link)
    }

    @Synchronized fun remove(link: LiveLink) { links.remove(link) }

    @Synchronized fun close() {
        closed = true
        calls.forEach { it.cancel() }
        calls.clear()
        links.toList().forEach { it.close() }
    }

    @Synchronized fun rememberCapabilities(reply: String) {
        checkActive()
        val json = runCatching { JSONObject(reply) }.getOrNull() ?: throw RelayException(RelayFailure.HOSTED_REPLY.kind)
        checkedAt = now()
        checked = true
        dictionary = json.opt("dictionary") == true
        pronunciations = json.opt("pronunciations") == true
        speechDictionary = json.opt("speech_dictionary") == true
        live = json.optJSONArray("live")?.let { ways -> (0 until ways.length()).any { ways.opt(it) == LIVE_SOCKET } } == true
    }

    /** Null when the service has not been asked in the last five minutes. */
    @Synchronized fun dictionarySupport(speech: Boolean): Boolean? =
        (if (speech) speechDictionary else dictionary).takeIf { fresh() }

    /** Whether the service takes a hold's audio as it is spoken. Null like [dictionarySupport]. */
    @Synchronized fun liveSupport(): Boolean? = live.takeIf { fresh() }

    private fun fresh() = checked && now() - checkedAt < 5 * 60_000L

    /** Read after [dictionarySupport], from the same reply. */
    @Synchronized fun takesPronunciations() = pronunciations
}

private const val HOSTED_JSON_BYTES = 64 * 1024 * 6 + 4096
private const val SPEECH_WORDS_BYTES = 8 + 8192

internal class HostedHostTransport(
    private val api: String,
    private val authorization: () -> String,
    private val session: HostedSession,
    private val onRejection: (HostedError) -> Unit = {},
    private val receipts: DictationReceipts? = null,
    private val continuation: String? = null,
    private val dictionary: DictionaryPrompt? = null,
    private val chunk: String? = null,
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val wallTime: () -> Long = System::currentTimeMillis,
    private val record: (Int, String, Long) -> Unit = { status, code, elapsed ->
        MuniaLog.i("Hosted inference status=$status outcome=$code total_ms=$elapsed")
    },
) : HostTransport {
    fun checkCapabilities(registerCancel: (() -> Unit) -> Unit = {}) {
        val reply = post(CAPABILITIES_JSON.toByteArray(), "application/json", 10_000L, null, registerCancel)
        session.rememberCapabilities(reply)
    }

    // A fresh process may have a saved choice but no capabilities. Ask before sending any words.
    private fun supportsDictionary(speech: Boolean, registerCancel: (() -> Unit) -> Unit): Boolean {
        session.dictionarySupport(speech)?.let { return it }
        checkCapabilities(registerCancel)
        return session.dictionarySupport(speech) == true
    }

    /** A failed check sends the recording without the words, unless the recording can't be sent either. */
    private fun takesSpeechWords(registerCancel: (() -> Unit) -> Unit): Boolean = try {
        supportsDictionary(speech = true, registerCancel)
    } catch (error: RelayException) {
        // A cancelled check reports the same failure as a lost network.
        if (RelayFailure.of(error) in setOf(RelayFailure.HOSTED_NETWORK, RelayFailure.HOSTED_SIGN_IN)) throw error
        false
    }

    override fun request(
        payload: ByteArray, contentType: String, timeoutMs: Long?, registerCancel: (() -> Unit) -> Unit,
    ): String {
        if (contentType == "audio/wav") {
            val words = dictionary?.speech?.takeIf { takesSpeechWords(registerCancel) }
            return post(if (words == null) payload else withSpeechWords(payload, words), contentType, timeoutMs, null, registerCancel)
        }
        // An unverified continuation would be counted as a separate request. Keep the raw text instead.
        if (receipts != null && continuation == null) throw RelayException(RelayFailure.HOSTED_REPLY.kind)
        val prompt = dictionary?.text
        val bytes = if (prompt != null && supportsDictionary(speech = false, registerCancel)) {
            val sent = if (session.takesPronunciations()) prompt else withoutPronunciations(prompt)
            JSONObject(String(payload, Charsets.UTF_8)).withDictionary(sent).toString().toByteArray()
        } else payload
        return post(bytes, contentType, timeoutMs, continuation, registerCancel)
    }

    private fun post(
        payload: ByteArray, contentType: String, timeoutMs: Long?, receipt: String?, registerCancel: (() -> Unit) -> Unit,
    ): String {
        session.checkActive()
        val maximum = if (contentType == "audio/wav") RELAY_HOST_MAX_WAV_BYTES + SPEECH_WORDS_BYTES else HOSTED_JSON_BYTES
        if (payload.size > maximum) throw RelayException(RelayFailure.HOSTED_TOO_LARGE.kind)
        session.backoff.current()?.let { throw RelayException(it.kind) }
        val started = now()
        var status = 0
        var outcome = "cancelled"
        var active: Call? = null
        try {
            val body = object : RequestBody() {
                override fun contentType() = contentType.toMediaType()
                override fun contentLength() = payload.size.toLong()
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) { sink.write(payload) }
            }
            val request = Request.Builder().url("$api/inference/v1/host")
                .header("Authorization", authorization()).post(body).apply {
                    receipt?.let { header(DICTATION_HEADER, it) }
                    if (chunk != null && contentType == "audio/wav") header(HOLD_HEADER, chunk)
                }.build()
            val call = hostedClient.newCall(request)
            call.timeout().timeout(timeoutMs ?: 240_000L, TimeUnit.MILLISECONDS)
            session.register(call)
            active = call
            registerCancel(call::cancel)
            call.execute().use { response ->
                status = response.code
                val source = checkNotNull(response.body).source()
                if (status == 200) {
                    if (source.request(RELAY_MAX_REQUEST_BYTES + 1L)) {
                        throw RelayException(RelayFailure.HOSTED_REPLY.kind)
                    }
                    val text = source.readUtf8()
                    session.checkActive()
                    outcome = "ok"
                    if (contentType == "audio/wav") receipts?.remember(text, response.header(DICTATION_HEADER))
                    return text
                }
                val errorBody = if (source.request(4097L)) "" else source.readUtf8()
                val error = HostedError.read(status, errorBody)
                val failure = error?.failure ?: RelayFailure.HOSTED_UNAVAILABLE
                if (status == 429 || status == 503) {
                    hostedRetryDelay(response.header("Retry-After"), wallTime())
                        ?.let { session.backoff.throttle(it, failure) }
                }
                error?.let(onRejection)
                throw RelayException(failure.kind, if (error == HostedError.QUOTA_EXHAUSTED) quotaResetAt(errorBody) else null)
            }
        } catch (error: RelayException) {
            outcome = HostedError.entries.firstOrNull { it.status == status && it.failure.kind == error.kind }?.code
                ?: error.kind
            throw error
        } catch (_: InterruptedIOException) {
            outcome = RelayFailure.HOSTED_TIMEOUT.kind
            throw RelayException(outcome)
        } catch (_: IOException) {
            session.checkActive()
            if (active?.isCanceled() == true) throw RelayException(RelayFailure.HOSTED_NETWORK.kind)
            outcome = RelayFailure.HOSTED_NETWORK.kind
            throw RelayException(outcome)
        } finally {
            active?.let(session::remove)
            record(status, outcome, now() - started)
        }
    }
}

internal val hostedClient = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(0, TimeUnit.SECONDS) // The per-call budget covers the whole inference.
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .build()

internal fun hostedTransport(
    context: Context, origin: HealthTarget, receipts: DictationReceipts? = null, continuation: String? = null,
    dictionary: DictionaryPrompt? = null, chunk: String? = null,
): HostedHostTransport {
    val service = AccountService(context)
    val token = origin.accountSession ?: throw RelayException(RelayFailure.HOSTED_SIGN_IN.kind)
    return HostedHostTransport(service.api, { service.hostedAuthorization(token) },
        service.hostedState(token), { service.hostedRejected(token, it) }, receipts, continuation, dictionary, chunk)
}

internal fun checkHostedHost(context: Context, session: String) {
    hostedTransport(context, HealthTarget(hostedHost, session)).checkCapabilities()
}
