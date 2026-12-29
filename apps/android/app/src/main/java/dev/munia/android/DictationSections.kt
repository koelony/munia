package dev.munia.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

internal data class DictationSection(
    val text: String,
    val gaps: List<Pair<ChunkSpan, RelayFailure>>,
    val last: Boolean,
    /** False when these words are the end result. */
    val polish: Boolean = true,
)

/** Main-thread queue shared by both dictation surfaces. Translate never enters this queue. */
internal class DictationSections(
    private val sameRoute: () -> Boolean,
    private val now: () -> Long,
    private val later: (Long, () -> Unit) -> (() -> Unit),
    private val send: (PolishRequest, PolishAttempt, (RelayEvent) -> Unit) -> Unit,
    private val polishSucceeded: () -> Unit,
    private val started: () -> Unit,
    private val stopped: () -> Unit,
    private val deliver: (DictationSection, DictationResult) -> Unit,
    private val prepare: (String) -> PolishRequest? = { polishPayload(it) },
) {
    private val pending = ArrayDeque<DictationSection>()
    private var activeSection: DictationSection? = null
    private var attempt: PolishAttempt? = null
    private var finish: ((String?, RawDictationReason?) -> Unit)? = null
    private var cancelDeadline: (() -> Unit)? = null
    val polishing get() = attempt != null

    fun add(text: String, gaps: List<Pair<ChunkSpan, RelayFailure>>, last: Boolean, polish: Boolean = true) {
        pending.addLast(DictationSection(text, gaps, last, polish))
        drain()
    }

    fun useRawText() {
        finish?.invoke(null, RawDictationReason.CANCELLED)
    }

    fun recoverUndelivered(): List<DictationSection> =
        (listOfNotNull(activeSection) + pending).also { discard() }

    fun discard() {
        pending.clear()
        attempt?.abandon()
        clearAttempt()
    }

    private fun clearAttempt() {
        cancelDeadline?.invoke()
        cancelDeadline = null
        finish = null
        attempt = null
        activeSection = null
    }

    private fun drain() {
        while (!polishing && pending.isNotEmpty()) {
            val section = pending.removeFirst()
            val text = section.text
            val reason = when {
                text.isBlank() -> null
                section.gaps.isNotEmpty() -> RawDictationReason.TRANSCRIPTION_GAP
                section.polish && !sameRoute() -> RawDictationReason.HOST_CHANGED
                else -> null
            }
            if (text.isBlank() || reason != null || !section.polish) {
                deliver(section, DictationResult(text, reason))
                continue
            }
            val request = prepare(text)
            if (request == null) {
                deliver(section, DictationResult(text, RawDictationReason.TOO_LONG))
                continue
            }
            polish(section, request)
        }
    }

    private fun polish(section: DictationSection, request: PolishRequest) {
        val current = PolishAttempt(section.text, request.timeoutMillis, now, sameRoute)
        activeSection = section
        attempt = current
        fun complete(answer: String?, reason: RawDictationReason?, hostedFailure: RelayEvent.Failed? = null) {
            val result = current.complete(answer, reason, hostedFailure) ?: return
            clearAttempt()
            stopped()
            deliver(section, result)
            drain()
        }
        finish = { answer, reason -> complete(answer, reason) }
        started()
        updateDeadline()
        send(request, current) { event ->
            if (attempt !== current) return@send
            when (event) {
                RelayEvent.Sending -> updateDeadline()
                is RelayEvent.Transcript -> {
                    val reply = readPolishResponse(event.text)
                    if (reply.text != null && sameRoute()) polishSucceeded()
                    complete(reply.text, reply.failure)
                }
                is RelayEvent.Failed -> complete(null, when (event.failure) {
                    RelayFailure.TIMEOUT -> RawDictationReason.TIMED_OUT
                    RelayFailure.HOST_FAILED -> RawDictationReason.UPDATE_HOST
                    RelayFailure.ACCOUNT_ACCESS, RelayFailure.ACCOUNT_SESSION -> RawDictationReason.HOST_CHANGED
                    else -> RawDictationReason.POLISH_FAILED
                }, event.takeIf { it.failure.isHostedFailure })
                else -> Unit
            }
        }
    }

    private fun updateDeadline() {
        val remaining = attempt?.timeLeftMillis() ?: return
        cancelDeadline?.invoke()
        if (remaining > 0) {
            cancelDeadline = later(remaining) { updateDeadline() }
        } else {
            finish?.invoke(null, RawDictationReason.TIMED_OUT)
        }
    }
}

internal fun DictationSections(
    context: Context,
    route: DictationRoute,
    sameRoute: () -> Boolean,
    started: () -> Unit,
    stopped: () -> Unit,
    deliver: (DictationSection, DictationResult) -> Unit,
): DictationSections {
    val main = Handler(Looper.getMainLooper())
    return DictationSections(sameRoute, SystemClock::elapsedRealtime, { wait, callback ->
        val task = Runnable(callback)
        main.postDelayed(task, wait)
        val cancel: () -> Unit = { main.removeCallbacks(task) }
        cancel
    }, { request, attempt, result ->
        attempt.cancelRequest = RelayClient.polish(context, route, request.payload, attempt, result)
    }, { RelayHealth.report(route.origin, null, ServiceHealthKind.POLISH) }, started, stopped, deliver,
        prepare = { polishPayload(it, route.dictionary) })
}

internal fun rawDictationNotice(
    context: Context, reason: RawDictationReason, inserted: Boolean, hostedFailure: RelayEvent.Failed? = null,
): String {
    val disposition = context.getString(if (inserted) R.string.relay_raw_inserted else R.string.relay_raw_kept)
    if (hostedFailure?.failure == RelayFailure.HOSTED_QUOTA)
        return "${cloudQuotaMessage(context, hostedFailure.quotaResetAt)} $disposition"
    if (hostedFailure != null) return "${hostedFailure.failure.title(context)}. $disposition"
    val message = when (reason) {
        RawDictationReason.POLISH_FAILED -> R.string.relay_raw_failed
        RawDictationReason.TIMED_OUT -> R.string.relay_raw_timeout
        RawDictationReason.TOO_LONG -> R.string.relay_raw_too_long
        RawDictationReason.CANCELLED -> R.string.relay_raw_cancelled
        RawDictationReason.HOST_CHANGED -> R.string.relay_raw_route_changed
        RawDictationReason.TRANSCRIPTION_GAP -> R.string.relay_raw_gap
        RawDictationReason.UPDATE_HOST -> R.string.relay_raw_update_host
        RawDictationReason.NOT_CONFIGURED -> R.string.relay_raw_not_configured
        RawDictationReason.HOST_BUSY -> R.string.relay_raw_host_busy
    }
    return context.getString(message, disposition)
}
