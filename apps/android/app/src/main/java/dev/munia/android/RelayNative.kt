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
    BAD_RESPONSE("bad-response"), NETWORK("network"), UNAVAILABLE("unavailable"), OTHER("other");

    fun title(): String = when (this) {
        NOT_APPROVED -> "This phone isn't approved yet"
        UNREACHABLE -> "Can't reach the Mac"
        TIMEOUT -> "The Mac didn't answer in time"
        BUSY -> "The Mac is busy"
        TOO_LARGE -> "Recording too large for Relay"
        HOST_FAILED -> "The Mac couldn't transcribe this"
        INVALID_PAIRING -> "Pairing details are invalid"
        BAD_RESPONSE -> "Unreadable reply from the Mac"
        NETWORK -> "The connection dropped"
        UNAVAILABLE -> "Relay isn't available on this device"
        OTHER -> "Relay failed"
    }

    fun advice(context: android.content.Context, device: RelayDevice): String {
        if (BuildConfig.DEBUG && device.locator.startsWith("https://")) {
            return if (hostMayReturn) "Check that the Mac is running. Open Account to check this phone’s registration."
            else "Open Account to check this phone’s registration and the Mac’s pairing decision."
        }
        if (this != UNREACHABLE && this != TIMEOUT && this != NETWORK) return advice(device.locator)
        val state = TailnetState.detect(context)
        return listOfNotNull(state.hint, RESCAN_TAILNET.takeUnless { device.hasTailnet },
            "Check that Munia Relay is running on the Mac.").joinToString(" ")
    }

    fun advice(locator: String): String = when (this) {
        NOT_APPROVED -> "Scan the Mac's current Relay code to request approval, or approve this phone's Endpoint ID under Advanced."
        UNREACHABLE -> "Check that the phone and Mac are on the same Wi-Fi or both on Tailscale, and that Munia Relay is running at $locator."
        TIMEOUT -> "Check that the phone and Mac are on the same Wi-Fi or both on Tailscale, and that Munia Relay is running at $locator, then try again."
        BUSY -> "Another device is using the Mac. Try again shortly."
        TOO_LARGE -> "Nothing was sent. Record a shorter take."
        HOST_FAILED -> "Nothing was inserted. Try again."
        INVALID_PAIRING -> "Scan the code on the Mac's Relay page again."
        BAD_RESPONSE -> "Nothing was inserted."
        NETWORK -> "Try again."
        UNAVAILABLE -> "This build supports 64-bit ARM phones."
        OTHER -> "Try again."
    }

    companion object {
        fun of(error: Throwable): RelayFailure {
            val kind = (error as? RelayException)?.kind ?: return OTHER
            return entries.firstOrNull { it.kind == kind } ?: OTHER
        }
    }
}
