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

    fun title(context: android.content.Context, device: RelayDevice? = null): String = when (this) {
        NOT_APPROVED -> if (device?.locator?.startsWith("https://") == true) context.getString(R.string.failure_offline) else context.getString(R.string.failure_unapproved)
        UNREACHABLE -> context.getString(R.string.failure_unreachable)
        TIMEOUT -> context.getString(R.string.failure_timeout)
        BUSY -> context.getString(R.string.failure_busy)
        TOO_LARGE -> context.getString(R.string.failure_large)
        TRANSLATION_FAILED -> context.getString(R.string.failure_translation)
        HOST_FAILED -> context.getString(R.string.failure_host_failed)
        INVALID_PAIRING -> context.getString(R.string.failure_invalid)
        BAD_RESPONSE -> context.getString(R.string.failure_reply)
        NETWORK -> context.getString(R.string.failure_dropped)
        UNAVAILABLE -> context.getString(R.string.failure_unavailable)
        OTHER -> context.getString(R.string.failure_failed)
        HOST_OFFLINE -> context.getString(R.string.failure_host_offline)
        ACCOUNT_ACCESS -> context.getString(R.string.failure_access)
        ACCOUNT_SESSION -> context.getString(R.string.sign_in_again)
        ACCOUNT_OFFLINE -> context.getString(R.string.failure_cloud_offline)
        ACCOUNT_BUSY -> context.getString(R.string.failure_cloud_busy)
        HOSTED_INVALID -> context.getString(R.string.failure_cloud_invalid)
        HOSTED_SIGN_IN -> context.getString(R.string.failure_cloud_login)
        HOSTED_PLAN -> context.getString(R.string.failure_cloud_plan)
        HOSTED_QUOTA -> context.getString(R.string.failure_quota)
        HOSTED_KIND -> context.getString(R.string.failure_unsupported)
        HOSTED_TOO_LARGE -> context.getString(R.string.failure_cloud_large)
        HOSTED_FAILED -> context.getString(R.string.failure_cloud_failed)
        HOSTED_LIMIT -> context.getString(R.string.failure_rate)
        HOSTED_BUSY -> context.getString(R.string.failure_cloud_busy)
        HOSTED_UNAVAILABLE -> context.getString(R.string.failure_cloud_unavailable)
        HOSTED_TIMEOUT -> context.getString(R.string.failure_cloud_timeout)
        HOSTED_NETWORK -> context.getString(R.string.failure_cloud_network)
        HOSTED_REPLY -> context.getString(R.string.failure_cloud_reply)
    }

    fun advice(context: android.content.Context, device: RelayDevice): String {
        if (isHostedFailure || this == TRANSLATION_FAILED || this == ACCOUNT_ACCESS || this == HOST_OFFLINE || this == ACCOUNT_SESSION || this == ACCOUNT_OFFLINE || this == ACCOUNT_BUSY) return advice(context, device.locator)
        if (BuildConfig.CLOUD_INTEGRATION && device.locator.startsWith("https://")) {
            return if (hostMayReturn) context.getString(R.string.failure_check_device)
            else context.getString(R.string.failure_check_account)
        }
        if (this != UNREACHABLE && this != TIMEOUT && this != NETWORK) return advice(context, device.locator)
        val state = TailnetState.detect(context)
        return listOfNotNull(context.getString(state.hint), context.getString(R.string.rescan_tailnet).takeUnless { device.hasTailnet },
            context.getString(R.string.failure_check_relay)).joinToString(" ")
    }

    fun advice(context: android.content.Context, locator: String): String = when (this) {
        NOT_APPROVED -> context.getString(R.string.failure_approve)
        UNREACHABLE -> context.getString(R.string.failure_check_network, locator)
        TIMEOUT -> context.getString(R.string.failure_retry_network, locator)
        BUSY -> context.getString(R.string.failure_busy_help)
        TOO_LARGE -> context.getString(R.string.failure_shorten)
        TRANSLATION_FAILED -> context.getString(R.string.failure_check_ai)
        HOST_FAILED -> context.getString(R.string.failure_retry_insert)
        INVALID_PAIRING -> context.getString(R.string.failure_current_code)
        BAD_RESPONSE -> context.getString(R.string.failure_no_insert)
        NETWORK -> context.getString(R.string.failure_retry_help)
        UNAVAILABLE -> context.getString(R.string.failure_arm)
        OTHER -> context.getString(R.string.failure_retry_help)
        HOST_OFFLINE -> context.getString(R.string.failure_turn_on)
        ACCOUNT_ACCESS -> context.getString(R.string.failure_pick_host)
        ACCOUNT_SESSION -> context.getString(R.string.failure_check_account)
        ACCOUNT_OFFLINE -> context.getString(R.string.failure_reconnect)
        ACCOUNT_BUSY -> context.getString(R.string.failure_retry_later)
        HOSTED_SIGN_IN -> context.getString(R.string.failure_sign_in_help)
        HOSTED_PLAN -> context.getString(R.string.failure_switch_host)
        HOSTED_QUOTA -> context.getString(R.string.failure_quota_help)
        HOSTED_KIND -> context.getString(R.string.failure_switch_feature)
        HOSTED_TOO_LARGE -> context.getString(R.string.failure_shorten_request)
        HOSTED_LIMIT, HOSTED_BUSY, HOSTED_UNAVAILABLE -> context.getString(R.string.failure_retry_later)
        HOSTED_NETWORK -> context.getString(R.string.failure_check_internet)
        HOSTED_INVALID, HOSTED_FAILED, HOSTED_TIMEOUT, HOSTED_REPLY -> context.getString(R.string.failure_retry_help)
    }

    companion object {
        fun of(error: Throwable): RelayFailure {
            if (error is AccountRateLimited) return ACCOUNT_BUSY
            val kind = (error as? RelayException)?.kind ?: return OTHER
            return entries.firstOrNull { it.kind == kind } ?: OTHER
        }
    }
}
