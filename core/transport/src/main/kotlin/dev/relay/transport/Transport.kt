package dev.relay.transport

/** An opaque byte-frame link to one peer. Acceptance is local and is not a recipient ACK. */
interface Transport {
    fun send(frame: ByteArray): SendResult

    /** Waits for the next frame, or returns null once the inbound link is closed and drained. */
    suspend fun receive(): ByteArray?

    /** Closes both directions of this link. Frames already queued may still be read. */
    fun close()

    enum class SendResult {
        ACCEPTED,
        INVALID_SIZE,
        QUEUE_FULL,
        CLOSED,
    }

    companion object {
        const val MAX_FRAME_BYTES = 4096
    }
}
