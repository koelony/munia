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
