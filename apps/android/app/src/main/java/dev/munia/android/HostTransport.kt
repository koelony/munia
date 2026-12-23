package dev.munia.android

import java.nio.ByteBuffer
import java.nio.ByteOrder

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

/**
 * Adds the words to expect after the audio, as one "kdic" RIFF chunk of UTF-8 JSON. They go in the
 * body because request headers can end up in logs.
 */
internal fun withSpeechWords(wave: ByteArray, words: String): ByteArray {
    val json = words.toByteArray()
    val size = wave.size + 8 + json.size + json.size % 2 // RIFF pads an odd-sized chunk with one byte.
    return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).put(wave)
        .put("kdic".toByteArray()).putInt(json.size).put(json).putInt(4, size - 8).array()
}
