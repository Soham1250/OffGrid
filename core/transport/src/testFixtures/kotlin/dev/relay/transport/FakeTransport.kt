package dev.relay.transport

import dev.relay.transport.Transport.SendResult
import kotlinx.coroutines.channels.Channel

/** Two in-memory endpoints with one bounded FIFO mailbox per direction. */
class FakeTransport private constructor(
    private val inbound: Channel<ByteArray>,
    private val outbound: Channel<ByteArray>,
) : Transport {
    override fun send(frame: ByteArray): SendResult {
        if (frame.size !in 1..Transport.MAX_FRAME_BYTES) return SendResult.INVALID_SIZE

        val result = outbound.trySend(frame.copyOf())
        return when {
            result.isSuccess -> SendResult.ACCEPTED
            result.isClosed -> SendResult.CLOSED
            else -> SendResult.QUEUE_FULL
        }
    }

    override suspend fun receive(): ByteArray? = inbound.receiveCatching().getOrNull()

    override fun close() {
        inbound.close()
        outbound.close()
    }

    companion object {
        fun pair(queueCapacity: Int = 16): Pair<FakeTransport, FakeTransport> {
            require(queueCapacity in 1..64)
            val toFirst = Channel<ByteArray>(queueCapacity)
            val toSecond = Channel<ByteArray>(queueCapacity)
            return FakeTransport(toFirst, toSecond) to FakeTransport(toSecond, toFirst)
        }
    }
}
