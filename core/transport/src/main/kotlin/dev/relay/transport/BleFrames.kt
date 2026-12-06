package dev.relay.transport

/**
 * Phase 1 fragments contain a little-endian sequence number and total frame length.
 * Each direction sends one frame at a time, starting at sequence zero.
 */
object BleFrames {
    const val DEFAULT_MTU = 23
    const val MAX_ATTRIBUTE_BYTES = 512
    private const val HEADER_BYTES = 4
    private const val TIMEOUT_MS = 10_000L

    /** A reserved zero-length header for closing the test session. */
    fun endSession(): ByteArray = ByteArray(HEADER_BYTES)

    fun attributeLimit(mtu: Int): Int = (mtu - 3).coerceIn(20, MAX_ATTRIBUTE_BYTES)

    fun fragment(frame: ByteArray, attributeLimit: Int): Sequence<ByteArray> {
        require(frame.size in 1..Transport.MAX_FRAME_BYTES)
        require(attributeLimit in 20..MAX_ATTRIBUTE_BYTES)
        return sequence {
            val payloadLimit = attributeLimit - HEADER_BYTES
            var offset = 0
            var index = 0
            while (offset < frame.size) {
                val end = minOf(offset + payloadLimit, frame.size)
                val packet = ByteArray(HEADER_BYTES + end - offset)
                packet[0] = index.toByte()
                packet[1] = (index shr 8).toByte()
                packet[2] = frame.size.toByte()
                packet[3] = (frame.size shr 8).toByte()
                frame.copyInto(packet, HEADER_BYTES, offset, end)
                yield(packet)
                offset = end
                index++
            }
        }
    }

    sealed interface Result {
        data object Pending : Result
        data object Invalid : Result
        data object EndOfSession : Result
        data class Complete(val frame: ByteArray) : Result
    }

    class Reassembler {
        private var frame: ByteArray? = null
        private var offset = 0
        private var nextIndex = 0
        private var expiresAt = 0L

        fun accept(packet: ByteArray, attributeLimit: Int, nowMs: Long): Result {
            if (nowMs >= expiresAt) reset()
            if (packet.size == HEADER_BYTES && readShort(packet, 0) == 0 && readShort(packet, 2) == 0) {
                reset()
                return Result.EndOfSession
            }
            if (packet.size !in (HEADER_BYTES + 1)..minOf(attributeLimit, MAX_ATTRIBUTE_BYTES)) {
                return invalid()
            }
            val index = readShort(packet, 0)
            val size = readShort(packet, 2)
            if (index == 0) {
                if (frame != null || size !in 1..Transport.MAX_FRAME_BYTES) return invalid()
                frame = ByteArray(size)
                expiresAt = nowMs + TIMEOUT_MS
            }
            val buffer = frame ?: return invalid()
            val count = packet.size - HEADER_BYTES
            if (size != buffer.size || index != nextIndex || count > buffer.size - offset) {
                return invalid()
            }
            packet.copyInto(buffer, offset, HEADER_BYTES)
            offset += count
            nextIndex++
            if (offset < buffer.size) return Result.Pending
            reset()
            return Result.Complete(buffer)
        }

        fun reset() {
            frame = null
            offset = 0
            nextIndex = 0
            expiresAt = 0
        }

        private fun invalid(): Result {
            reset()
            return Result.Invalid
        }

        private fun readShort(packet: ByteArray, offset: Int): Int =
            (packet[offset].toInt() and 255) or ((packet[offset + 1].toInt() and 255) shl 8)
    }
}
