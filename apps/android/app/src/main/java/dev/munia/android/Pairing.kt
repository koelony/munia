package dev.munia.android

import java.security.MessageDigest

/** How long the Mac keeps a pairing request open for approval. */
internal const val PAIRING_WINDOW_SECONDS = 60

/**
 * The 6-digit code both screens show: SHA-256 over the raw 32-byte Host key, the raw 32-byte
 * phone key and the raw 16-byte token, in that order; the first four digest bytes as an unsigned
 * big-endian integer, mod 1,000,000, zero-padded.
 */
internal fun confirmationCode(hostEndpointId: String, phoneEndpointId: String, token: ByteArray): String {
    require(token.size == RelayPairingPayload.TOKEN_BYTES) { "The pairing token must be 16 bytes." }
    val digest = MessageDigest.getInstance("SHA-256").run {
        update(hostEndpointId.hexBytes())
        update(phoneEndpointId.hexBytes())
        update(token)
        digest()
    }
    val value = (0 until 4).fold(0L) { acc, index -> (acc shl 8) or (digest[index].toLong() and 0xff) }
    return (value % 1_000_000).toString().padStart(6, '0')
}

/** "482913" → "482 913" for reading aloud and comparing at a glance. */
internal fun groupedCode(code: String) = "${code.take(3)} ${code.drop(3)}"

internal fun String.hexBytes(): ByteArray {
    require(length == 64 && all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
        "An Endpoint ID has 64 hexadecimal digits."
    }
    return ByteArray(32) { index -> substring(index * 2, index * 2 + 2).toInt(16).toByte() }
}

/** The name shown in the Mac's approval prompt: trimmed, no control characters, 1–64 characters. */
internal fun pairingDeviceName(deviceName: String?, model: String?): String {
    fun clean(name: String?): String? {
        val text = name.orEmpty().filterNot(Char::isISOControl).trim()
        if (text.isEmpty()) return null
        val end = if (text.codePointCount(0, text.length) > 64) text.offsetByCodePoints(0, 64) else text.length
        return text.substring(0, end).trim().ifEmpty { null }
    }
    return clean(deviceName) ?: clean(model) ?: "Mobile device"
}

/** The Host's single reply in protocol 2. Unknown or missing values count as [ERROR]. */
internal enum class PairingStatus(val wire: String) {
    APPROVED("approved"), DENIED("denied"), EXPIRED("expired"), INVALID_TOKEN("invalid_token"),
    BUSY("busy"), ERROR("error");

    companion object {
        fun of(wire: String?) = entries.firstOrNull { it.wire == wire } ?: ERROR
    }
}

/** What a pairing attempt ended with. */
internal sealed interface PairingOutcome {
    data class Replied(val status: PairingStatus) : PairingOutcome
    /** The Mac never answered within the client's 70 s window. */
    data object NoAnswer : PairingOutcome
    data class Failed(val failure: RelayFailure) : PairingOutcome
}

/** Sends one pairing request. Implementations call back on the main thread exactly once. */
internal fun interface PairingTransport {
    /** Starts the request and returns a cancel action; a cancelled request never calls back. */
    fun request(payload: RelayPairingPayload, phoneSeed: ByteArray, deviceName: String, onSent: () -> Unit,
        onDone: (PairingOutcome) -> Unit): () -> Unit
}

/**
 * The pairing screen's state. [PairingFlow] moves between these in response to the user and the
 * transport; it has no Android dependencies so it can be unit tested.
 */
internal sealed interface PairingState {
    /** "Connect to <hostName>?" with Request connection and Cancel. */
    data object Confirm : PairingState
    /** Opening QUIC and sending the request; the code is already shown. */
    data object Sending : PairingState
    /** The request reached the Mac; waiting for approval. */
    data object Waiting : PairingState
    data object Approved : PairingState
    /** Denied, busy, no answer or a transport error: Retry reuses the same token. */
    data class Retryable(val reason: Reason) : PairingState
    /** Expired or invalid token: the only way on is to rescan the Mac's code. */
    data object Rescan : PairingState

    enum class Reason { DENIED, BUSY, NO_ANSWER, ERROR }
}

internal class PairingFlow(private val payload: RelayPairingPayload) {
    var state: PairingState = PairingState.Confirm
        private set
    /** The transport failure behind an ERROR, when there is one. */
    var failure: RelayFailure? = null
        private set

    val canRequest get() = state == PairingState.Confirm || state is PairingState.Retryable

    fun request(): Boolean {
        if (!canRequest || !payload.requestsConnection) return false
        failure = null
        state = PairingState.Sending
        return true
    }

    fun sent() {
        if (state == PairingState.Sending) state = PairingState.Waiting
    }

    /** User cancelled while sending or waiting: back to Confirm, token kept for another try. */
    fun cancel() {
        if (state == PairingState.Sending || state == PairingState.Waiting) state = PairingState.Confirm
    }

    fun finish(outcome: PairingOutcome) {
        if (state != PairingState.Sending && state != PairingState.Waiting) return
        state = when (outcome) {
            is PairingOutcome.Replied -> when (outcome.status) {
                PairingStatus.APPROVED -> PairingState.Approved
                PairingStatus.DENIED -> PairingState.Retryable(PairingState.Reason.DENIED)
                PairingStatus.BUSY -> PairingState.Retryable(PairingState.Reason.BUSY)
                PairingStatus.EXPIRED, PairingStatus.INVALID_TOKEN -> PairingState.Rescan
                PairingStatus.ERROR -> PairingState.Retryable(PairingState.Reason.ERROR)
            }
            PairingOutcome.NoAnswer -> PairingState.Retryable(PairingState.Reason.NO_ANSWER)
            is PairingOutcome.Failed -> {
                failure = outcome.failure
                PairingState.Retryable(PairingState.Reason.ERROR)
            }
        }
        // Approval burns the token and a rescan replaces it; deny and timeouts keep it for Retry.
        if (state == PairingState.Approved || state == PairingState.Rescan) payload.forget()
    }
}
