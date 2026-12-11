package dev.relay.mesh

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.UUID

internal const val PAGE = 16
internal sealed interface Frame {
    data class Hello(val node: Long) : Frame
    data class Topology(val links: List<LinkReport>) : Frame
    data class Offer(val ids: List<UUID>) : Frame
    data class Want(val ids: List<UUID>) : Frame
    data class Data(val packet: Packet) : Frame
    data class Skip(val id: UUID) : Frame
    data class Stored(val id: UUID, val accepted: Boolean) : Frame
}

class MeshProtocolException : Exception("Invalid mesh test exchange")

// Version 1 uses only definite CBOR arrays, unsigned integers and 16-byte strings.
// No general-purpose object decoding, recursion or allocation from a wire length.
internal object MeshWire {
    fun encode(frame: Frame): ByteArray {
        val out = ByteArrayOutputStream()
        fun number(value: Long, major: Int = 0) {
            require(value >= 0)
            val base = major shl 5
            if (value < 24) {
                out.write(base + value.toInt())
                return
            }
            val size = when (value) { in 24..255 -> 1; in 256..65535 -> 2; in 65536..0xffffffffL -> 4; else -> 8 }
            out.write(base + 24 + Integer.numberOfTrailingZeros(size))
            for (i in size - 1 downTo 0) out.write((value ushr (i * 8)).toInt())
        }
        fun uuid(id: UUID) {
            out.write(0x50)
            out.write(ByteBuffer.allocate(16).putLong(id.mostSignificantBits).putLong(id.leastSignificantBits).array())
        }
        fun header(fields: Int, type: Int) {
            number((fields + 2).toLong(), 4)
            number(1)
            number(type.toLong())
        }
        fun page(type: Int, ids: List<UUID>) {
            require(ids.size <= PAGE)
            header(ids.size, type)
            ids.forEach(::uuid)
        }
        when (frame) {
            is Frame.Hello -> { header(1, 0); number(frame.node) }
            is Frame.Topology -> {
                require(frame.links.size <= MAX_LINKS)
                header(1, 11)
                val data = ByteBuffer.allocate(frame.links.size * 25)
                for (link in frame.links) {
                    data.putLong(link.first).putLong(link.second).putLong(link.stamp).put(if (link.up) 1 else 0)
                }
                number(data.capacity().toLong(), 2)
                out.write(data.array())
            }
            is Frame.Offer -> page(1, frame.ids)
            is Frame.Want -> page(2, frame.ids)
            is Frame.Data -> with(frame.packet) {
                val secure = kind.authenticated
                header(if (secure) 9 else 8, kind.tag)
                uuid(id)
                number(source)
                number(destination)
                number(created)
                number(expires)
                number(hops.toLong())
                number(limit.toLong())
                uuid(body)
                if (secure) { val bytes = sealed.encodeToByteArray(); require(bytes.size <= 3900); number(bytes.size.toLong(), 2); out.write(bytes) }
            }
            is Frame.Skip -> { header(1, 5); uuid(frame.id) }
            is Frame.Stored -> { header(2, 6); uuid(frame.id); number(if (frame.accepted) 1 else 0) }
        }
        return out.toByteArray()
    }

    fun decode(bytes: ByteArray): Frame {
        fun checkWire(ok: Boolean) { if (!ok) throw MeshProtocolException() }
        checkWire(bytes.size in 3..4096)
        val input = ByteBuffer.wrap(bytes)
        fun byte(): Int {
            checkWire(input.hasRemaining())
            return input.get().toInt() and 255
        }
        fun number(major: Int = 0): Long {
            val head = byte()
            checkWire(head ushr 5 == major)
            val add = head and 31
            if (add < 24) return add.toLong()
            checkWire(add in 24..27)
            val size = 1 shl (add - 24)
            var value = 0L
            repeat(size) { value = (value shl 8) or byte().toLong() }
            val min = when (size) { 1 -> 24L; 2 -> 256L; 4 -> 65536L; else -> 0x1_0000_0000L }
            checkWire(value >= min)
            return value
        }
        fun uuid(): UUID {
            checkWire(byte() == 0x50 && input.remaining() >= 16)
            return UUID(input.long, input.long)
        }
        fun hops() = number().also { checkWire(it <= MAX_HOPS) }.toInt()
        val size = number(4)
        checkWire(size in 2..(PAGE + 2) && number() == 1L)
        val type = number()
        val frame = when (type) {
            0L -> { checkWire(size == 3L); Frame.Hello(number().also { checkWire(validNode(it)) }) }
            1L, 2L -> {
                val ids = List(size.toInt() - 2) { uuid() }
                checkWire(ids.distinct().size == ids.size)
                if (type == 1L) Frame.Offer(ids) else Frame.Want(ids)
            }
            11L -> {
                checkWire(size == 3L)
                val length = number(2)
                checkWire(length == input.remaining().toLong() && length <= MAX_LINKS * 25 && length % 25 == 0L)
                val links = List(length.toInt() / 25) {
                    val first = input.long
                    val second = input.long
                    val stamp = input.long
                    val state = byte()
                    checkWire(first > 0 && second > first && stamp >= 0 && state <= 1)
                    LinkReport(first, second, stamp, state == 1)
                }
                Frame.Topology(links)
            }
            3L, 4L, 7L, 8L, 9L, 10L -> {
                val secure = type >= 7
                checkWire(size == (if (secure) 11L else 10L))
                Frame.Data(Packet(uuid(), Kind.entries.first { it.tag.toLong() == type },
                    number(), number(), number(), number(), hops(), hops(), uuid(), if (secure) {
                        val length = number(2)
                        checkWire(length in 1..3900 && input.remaining().toLong() == length)
                        ByteArray(length.toInt()).also { input.get(it) }.toString(Charsets.US_ASCII)
                    } else ""))
            }
            5L -> { checkWire(size == 3L); Frame.Skip(uuid()) }
            6L -> {
                checkWire(size == 4L)
                Frame.Stored(uuid(), number().also { checkWire(it <= 1) } == 1L)
            }
            else -> throw MeshProtocolException()
        }
        checkWire(!input.hasRemaining())
        return frame
    }
}

/** The Room adapter stores the same versioned packet representation as the link. */
fun Packet.encode(): ByteArray = MeshWire.encode(Frame.Data(this))
fun decodePacket(bytes: ByteArray): Packet =
    (MeshWire.decode(bytes) as? Frame.Data)?.packet ?: throw MeshProtocolException()
