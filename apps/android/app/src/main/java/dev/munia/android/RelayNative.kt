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
    val available: Boolean = BuildConfig.CLOUD_INTEGRATION && try {
        System.loadLibrary("relay_jni")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    init {
        if (available) {
            init(MuniaApp.instance)
            if (BuildConfig.DIAGNOSTICS_LOG) initializeNativeLog()
        }
    }

    @JvmStatic private external fun init(context: Context)
    @JvmStatic external fun endpointId(seed: ByteArray): String
    @JvmStatic external fun open(seed: ByteArray, host: String, locators: String): Long
    @JvmStatic external fun openCloud(seed: ByteArray, host: String, locator: String, ca: ByteArray?, direct: String?): Long
    @JvmStatic external fun networkChanged()
    @JvmStatic external fun isOpen(handle: Long): Boolean
    @JvmStatic external fun uploadMillis(handle: Long): Long
    @JvmStatic external fun probe(token: Long, seed: ByteArray, host: String, locator: String,
        ca: ByteArray?, direct: String?, timeoutMs: Long, locators: Boolean, explicit: Boolean): String
    @JvmStatic external fun path(handle: Long): String
    @JvmStatic external fun request(handle: Long, wave: ByteArray): String
    @JvmStatic external fun requestTimed(handle: Long, payload: ByteArray, timeoutMs: Long): String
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

/**
 * Thrown by the bridge as `kind: detail`; [kind] is one of the values in [RelayFailure]. JNI looks up the
 * constructor that takes only a message. Without it, a failed call throws NoSuchMethodError instead.
 */
internal class RelayException @JvmOverloads constructor(
    message: String, val quotaResetAt: java.time.Instant? = null,
) : IOException(message) {
    val kind: String get() = message.orEmpty().substringBefore(':')
}

internal class AccountRateLimited : IllegalStateException("Koelony Cloud is busy. Try again shortly.")

/** User-facing Relay outcomes. The text never includes audio, transcripts or keys. */
internal enum class RelayFailure(val kind: String) {
    NOT_APPROVED("not-approved"), UNREACHABLE("unreachable"), TIMEOUT("timeout"), BUSY("busy"),
    TOO_LARGE("too-large"), HOST_FAILED("host-failed"), TRANSLATION_FAILED("translation-failed"), INVALID_PAIRING("invalid-pairing"),
    BAD_RESPONSE("bad-response"), NETWORK("network"), UNAVAILABLE("unavailable"), OTHER("other"),
    HOST_OFFLINE("host-offline"), ACCOUNT_SESSION("account-session"), ACCOUNT_OFFLINE("account-offline"), ACCOUNT_ACCESS("account-access"), ACCOUNT_BUSY("account-busy"),
    HOSTED_INVALID("hosted-invalid"), HOSTED_SIGN_IN("hosted-sign-in"), HOSTED_PLAN("hosted-plan"), HOSTED_QUOTA("hosted-quota"),
    HOSTED_KIND("hosted-kind"), HOSTED_TOO_LARGE("hosted-too-large"), HOSTED_FAILED("hosted-failed"),
    HOSTED_LIMIT("hosted-limit"), HOSTED_BUSY("hosted-busy"), HOSTED_UNAVAILABLE("hosted-unavailable"),
    HOSTED_TIMEOUT("hosted-timeout"), HOSTED_NETWORK("hosted-network"), HOSTED_REPLY("hosted-reply");

    val isHostedFailure get() = kind.startsWith("hosted-")

    fun title(device: RelayDevice? = null): String = when (this) {
        NOT_APPROVED -> if (device?.locator?.startsWith("https://") == true) "Offline" else "This device isn't approved yet"
        UNREACHABLE -> "Can't reach the other device"
        TIMEOUT -> "The other device didn't answer in time"
        BUSY -> "The other device is busy"
        TOO_LARGE -> "Recording too large for Relay"
        TRANSLATION_FAILED -> "Translation unavailable"
        HOST_FAILED -> "The other device couldn't transcribe this"
        INVALID_PAIRING -> "Pairing details are invalid"
        BAD_RESPONSE -> "Unreadable reply from the other device"
        NETWORK -> "The connection dropped"
        UNAVAILABLE -> "Relay isn't available on this device"
        OTHER -> "Relay failed"
        HOST_OFFLINE -> "Selected host is offline"
        ACCOUNT_ACCESS -> "Could not connect to the selected host"
        ACCOUNT_SESSION -> "Sign in again"
        ACCOUNT_OFFLINE -> "Koelony Cloud is offline"
        ACCOUNT_BUSY -> "Koelony Cloud is busy"
        HOSTED_INVALID -> "Koelony Cloud couldn’t read this request"
        HOSTED_SIGN_IN -> "Sign in again to use Koelony Cloud"
        HOSTED_PLAN -> "Koelony Cloud isn’t available on this plan"
        HOSTED_QUOTA -> "Weekly Cloud words used up"
        HOSTED_KIND -> "This feature is unavailable on Koelony Cloud"
        HOSTED_TOO_LARGE -> "Request too large for Koelony Cloud"
        HOSTED_FAILED -> "Koelony Cloud couldn’t process this request"
        HOSTED_LIMIT -> "Too many Koelony Cloud requests"
        HOSTED_BUSY -> "Koelony Cloud is busy"
        HOSTED_UNAVAILABLE -> "Koelony Cloud is unavailable"
        HOSTED_TIMEOUT -> "Koelony Cloud didn’t answer in time"
        HOSTED_NETWORK -> "Can’t connect to Koelony Cloud"
        HOSTED_REPLY -> "Unreadable reply from Koelony Cloud"
    }

    fun advice(context: android.content.Context, device: RelayDevice): String {
        if (isHostedFailure || this == TRANSLATION_FAILED || this == ACCOUNT_ACCESS || this == HOST_OFFLINE || this == ACCOUNT_SESSION || this == ACCOUNT_OFFLINE || this == ACCOUNT_BUSY) return advice(device.locator)
        if (BuildConfig.CLOUD_INTEGRATION && device.locator.startsWith("https://")) {
            return if (hostMayReturn) "Check that the other device is running. Open Account to check this device’s registration."
            else "Open Account to check this device’s registration."
        }
        if (this != UNREACHABLE && this != TIMEOUT && this != NETWORK) return advice(device.locator)
        val state = TailnetState.detect(context)
        return listOfNotNull(state.hint, RESCAN_TAILNET.takeUnless { device.hasTailnet },
            "Check that Munia Relay is running on the other device.").joinToString(" ")
    }

    fun advice(locator: String): String = when (this) {
        NOT_APPROVED -> "Scan the other device’s QR code or enter its current pairing details. Then allow the request on the other device."
        UNREACHABLE -> "Check that both devices are on the same Wi-Fi or both on Tailscale, and that Munia Relay is running at $locator."
        TIMEOUT -> "Check that both devices are on the same Wi-Fi or both on Tailscale, and that Munia Relay is running at $locator, then try again."
        BUSY -> "Relay is busy. Try again shortly."
        TOO_LARGE -> "Nothing was sent. Record a shorter take."
        TRANSLATION_FAILED -> "Check the AI service and translation settings on the host, then try again."
        HOST_FAILED -> "Nothing was inserted. Try again."
        INVALID_PAIRING -> "Use the current pairing code from the other device’s Relay page."
        BAD_RESPONSE -> "Nothing was inserted."
        NETWORK -> "Try again."
        UNAVAILABLE -> "This build supports 64-bit ARM devices."
        OTHER -> "Try again."
        HOST_OFFLINE -> "Choose an available host in Settings or turn the selected host on."
        ACCOUNT_ACCESS -> "Choose an available host in Settings."
        ACCOUNT_SESSION -> "Open Account to check this device’s registration."
        ACCOUNT_OFFLINE -> "The connection will return when Koelony Cloud is available."
        ACCOUNT_BUSY -> "Try again shortly."
        HOSTED_SIGN_IN -> "Open Account to sign in."
        HOSTED_PLAN -> "Choose another host in Settings."
        HOSTED_QUOTA -> "Pair a device in Settings or try again after the weekly reset."
        HOSTED_KIND -> "Choose another host to use this feature."
        HOSTED_TOO_LARGE -> "Try a shorter recording or less text."
        HOSTED_LIMIT, HOSTED_BUSY, HOSTED_UNAVAILABLE -> "Try again shortly."
        HOSTED_NETWORK -> "Check your internet connection and try again."
        HOSTED_INVALID, HOSTED_FAILED, HOSTED_TIMEOUT, HOSTED_REPLY -> "Try again."
    }

    companion object {
        fun of(error: Throwable): RelayFailure {
            if (error is AccountRateLimited) return ACCOUNT_BUSY
            val kind = (error as? RelayException)?.kind ?: return OTHER
            return entries.firstOrNull { it.kind == kind } ?: OTHER
        }
    }
}
