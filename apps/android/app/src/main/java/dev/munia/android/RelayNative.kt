package dev.munia.android

import android.content.Context
import java.io.IOException

/**
 * The Rust KoelRelay bridge in `apps/android/native`. Every call except [init] and [endpointId]
 * blocks on network I/O, so call them from a worker thread. A handle from [open] must be passed to
 * [close] exactly once.
 */
internal object RelayNative {
    /** False when the ABI has no bridge, for example a 32-bit or x86 device. */
    val available: Boolean = try {
        System.loadLibrary("relay_jni")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    fun initialize(context: Context) {
        if (available) init(context.applicationContext)
    }

    @JvmStatic private external fun init(context: Context)
    @JvmStatic external fun endpointId(seed: ByteArray): String
    @JvmStatic external fun open(seed: ByteArray, host: String, locators: String): Long
    @JvmStatic external fun openCloud(seed: ByteArray, host: String, locator: String, ca: ByteArray?): Long
    @JvmStatic external fun path(handle: Long): String
    @JvmStatic external fun request(handle: Long, wave: ByteArray): String
    @JvmStatic external fun close(handle: Long)

    // Request-to-connect pairing (protocol 2). A cancel token may be cancelled from any thread and
    // is dropped once with pairDropToken; a pairOpen handle is used on one worker thread and closed
    // once with pairClose.
    @JvmStatic external fun resolveShortCode(seed: ByteArray, locator: String, code: String): String
    @JvmStatic external fun pairToken(): Long
    @JvmStatic external fun pairCancel(token: Long)
    @JvmStatic external fun pairDropToken(token: Long)
    @JvmStatic external fun pairOpen(token: Long, seed: ByteArray, host: String, locators: String, request: ByteArray): Long
    @JvmStatic external fun pairAwait(handle: Long): ByteArray
    @JvmStatic external fun pairClose(handle: Long)
}

/** Thrown by the bridge as `kind: detail`; [kind] is one of the values in [RelayFailure]. */
internal class RelayException(message: String) : IOException(message) {
    val kind: String get() = message.orEmpty().substringBefore(':')
}

/** User-facing Relay outcomes. The text never includes audio, transcripts or keys. */
internal enum class RelayFailure(val kind: String) {
    NOT_APPROVED("not-approved"), UNREACHABLE("unreachable"), TIMEOUT("timeout"), BUSY("busy"),
    TOO_LARGE("too-large"), HOST_FAILED("host-failed"), INVALID_PAIRING("invalid-pairing"),
    BAD_RESPONSE("bad-response"), NETWORK("network"), UNAVAILABLE("unavailable"), OTHER("other"),
    ACCOUNT_SESSION("account-session"), ACCOUNT_OFFLINE("account-offline");

    fun title(device: RelayDevice? = null): String = when (this) {
        NOT_APPROVED -> if (device?.locator?.startsWith("https://") == true) "Offline" else "This device isn't approved yet"
        UNREACHABLE -> "Can't reach the other device"
        TIMEOUT -> "The other device didn't answer in time"
        BUSY -> "The other device is busy"
        TOO_LARGE -> "Recording too large for Relay"
        HOST_FAILED -> "The other device couldn't transcribe this"
        INVALID_PAIRING -> "Pairing details are invalid"
        BAD_RESPONSE -> "Unreadable reply from the other device"
        NETWORK -> "The connection dropped"
        UNAVAILABLE -> "Relay isn't available on this device"
        OTHER -> "Relay failed"
        ACCOUNT_SESSION -> "Sign in again"
        ACCOUNT_OFFLINE -> "Koel Cloud is offline"
    }

    fun advice(context: android.content.Context, device: RelayDevice): String {
        if (this == ACCOUNT_SESSION || this == ACCOUNT_OFFLINE) return advice(device.locator)
        if (BuildConfig.DEBUG && device.locator.startsWith("https://")) {
            return if (hostMayReturn) "Check that the other device is running. Open Account to check this device’s registration."
            else "Open Account to check this device’s registration."
        }
        if (this != UNREACHABLE && this != TIMEOUT && this != NETWORK) return advice(device.locator)
        val state = TailnetState.detect(context)
        return listOfNotNull(state.hint, RESCAN_TAILNET.takeUnless { device.hasTailnet },
            "Check that Munia Relay is running on the other device.").joinToString(" ")
    }

    fun advice(locator: String): String = when (this) {
        NOT_APPROVED -> "Scan or paste the other device’s current pairing code. For a version 1 code, approve this device’s Endpoint ID on the other device."
        UNREACHABLE -> "Check that both devices are on the same Wi-Fi or both on Tailscale, and that Munia Relay is running at $locator."
        TIMEOUT -> "Check that both devices are on the same Wi-Fi or both on Tailscale, and that Munia Relay is running at $locator, then try again."
        BUSY -> "Relay is busy. Try again shortly."
        TOO_LARGE -> "Nothing was sent. Record a shorter take."
        HOST_FAILED -> "Nothing was inserted. Try again."
        INVALID_PAIRING -> "Use the current pairing code from the other device’s Relay page."
        BAD_RESPONSE -> "Nothing was inserted."
        NETWORK -> "Try again."
        UNAVAILABLE -> "This build supports 64-bit ARM devices."
        OTHER -> "Try again."
        ACCOUNT_SESSION -> "Open Account to check this device’s registration."
        ACCOUNT_OFFLINE -> "The connection will return when Koel Cloud is available."
    }

    companion object {
        fun of(error: Throwable): RelayFailure {
            val kind = (error as? RelayException)?.kind ?: return OTHER
            return entries.firstOrNull { it.kind == kind } ?: OTHER
        }
    }
}
