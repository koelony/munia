package dev.munia.android

/** Gets a recording as it is captured, on the capture thread. Each chunk is exactly what its file holds. */
internal interface AudioTap {
    /** More of the open chunk. [buffer] is used again afterwards. */
    fun samples(buffer: ShortArray, count: Int)

    /** The open chunk is complete, and what follows belongs to the next one. */
    fun cut()

    /** Nobody has spoken for some seconds, and nothing is sent until somebody does. */
    fun quiet() = Unit

    /** The recording is over. Not called for one that was discarded. */
    fun end()
}

/** Sends a copy of the open chunk and returns how to stop waiting for the answer. */
internal typealias QuickRequest = (OpenAudio, (RelayEvent) -> Unit) -> (() -> Unit)

/** Gets the words of an open chunk so far, on the main thread. `took` is how long recognition needed. */
internal typealias LiveDraft = (index: Int, words: String, took: Long) -> Unit

/** Text for one hold on Koelony Cloud while the person speaks. On the main thread, apart from [AudioTap]. */
internal interface LiveHold : AudioTap {
    /** The service takes the audio as it is spoken, so a finished chunk is no request of its own. Any thread. */
    val streaming: Boolean

    /** Gets the final words of a chunk, in recording order. Falls back to an ordinary request. */
    fun finish(piece: CapturedChunk, onEvent: (RelayEvent) -> Unit): () -> Unit

    /** Forgets whatever has no final words yet. */
    fun close()
}

/** A connection that takes one hold. It keeps what it gets until it is open. */
internal interface LiveLink {
    fun text(message: String)
    fun audio(frame: ByteArray)
    fun close()
}

/** Called from any thread. */
internal interface LiveLinkEvents {
    /** From here on, audio may have left the device. */
    fun connected()
    fun message(text: String)
    fun closed(outcome: String)
}

/** Connects on a background thread. Throws [RelayException] when it can't. */
internal typealias LiveOpener = (LiveLinkEvents) -> LiveLink
