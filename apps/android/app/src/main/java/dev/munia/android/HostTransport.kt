package dev.munia.android

/** The voice pipeline builds the same payload and consumes the same host result on either route. */
internal fun interface HostTransport {
    fun request(payload: ByteArray, contentType: String, timeoutMs: Long?, registerCancel: (() -> Unit) -> Unit): String
}

internal class RelayHostTransport(private val handle: Long) : HostTransport {
    override fun request(
        payload: ByteArray, contentType: String, timeoutMs: Long?, registerCancel: (() -> Unit) -> Unit,
    ): String = if (timeoutMs == null) RelayNative.request(handle, payload)
        else RelayNative.requestTimed(handle, payload, timeoutMs)
}

internal interface DictationReceipts {
    fun remember(text: String, receipt: String?)
    fun forText(text: String): String?
}
